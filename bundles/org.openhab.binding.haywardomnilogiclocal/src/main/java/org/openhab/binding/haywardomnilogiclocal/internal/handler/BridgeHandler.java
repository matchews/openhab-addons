/*
 * Copyright (c) 2010-2025 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.haywardomnilogiclocal.internal.handler;

import java.io.IOException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.haywardomnilogiclocal.internal.BindingConstants;
import org.openhab.binding.haywardomnilogiclocal.internal.HaywardConfig;
import org.openhab.binding.haywardomnilogiclocal.internal.HaywardDynamicStateDescriptionProvider;
import org.openhab.binding.haywardomnilogiclocal.internal.HaywardException;
import org.openhab.binding.haywardomnilogiclocal.internal.HaywardThingHandler;
import org.openhab.binding.haywardomnilogiclocal.internal.MessageType;
import org.openhab.binding.haywardomnilogiclocal.internal.TypeToRequest;
import org.openhab.binding.haywardomnilogiclocal.internal.config.ConfigParser;
import org.openhab.binding.haywardomnilogiclocal.internal.config.MspConfig;
import org.openhab.binding.haywardomnilogiclocal.internal.discovery.HaywardDiscoveryService;
import org.openhab.binding.haywardomnilogiclocal.internal.net.CommandBuilder;
import org.openhab.binding.haywardomnilogiclocal.internal.net.UdpClient;
import org.openhab.binding.haywardomnilogiclocal.internal.net.UdpMessage;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.binding.BaseBridgeHandler;
import org.openhab.core.thing.binding.ThingHandlerService;
import org.openhab.core.thing.binding.builder.BridgeBuilder;
import org.openhab.core.types.Command;
import org.openhab.core.types.StateDescriptionFragment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link BridgeHandler} is responsible for handling commands, which are
 * sent to one of the channels.
 *
 * @author Matt Myers - Initial contribution
 */

@NonNullByDefault
public class BridgeHandler extends BaseBridgeHandler {
    private final Logger logger = LoggerFactory.getLogger(BridgeHandler.class);
    private static final int UDP_PORT = 10444;
    private final HaywardDynamicStateDescriptionProvider stateDescriptionProvider;
    private @Nullable UdpClient udpClient;
    private @Nullable ScheduledFuture<?> initializeFuture;
    private @Nullable ScheduledFuture<?> pollTelemetryFuture;
    private @Nullable ScheduledFuture<?> pollTelemetryResume;
    private @Nullable ScheduledFuture<?> pollAlarmsFuture;
    private int commFailureCount;
    private HaywardConfig haywardConfig = getConfig().as(HaywardConfig.class);
    @Nullable
    private MspConfig mspConfig;
    public String units = "Standard";
    private final ConcurrentHashMap<String, String> filterValvePositionByBow = new ConcurrentHashMap<>();

    private static final int ALARM_POLL_PERIOD = 0;
    private static final int TELEMETRY_POLL_PERIOD = 60;
    private static final int TELEMETRY_POLL_PERIOD_FAST = 3;
    private static final int POST_COMMAND_DELAY_SECONDS = 3;
    private static final int POST_COMMAND_DURATION_SECONDS = 30;

    public @Nullable String getFilterValvePositionForBow(String bowID) {
        return filterValvePositionByBow.get(bowID);
    }

    public void updateFilterValvePositionForBow(String bowId, String valvePosition) {
        filterValvePositionByBow.put(bowId, valvePosition);
    }

    // ToDO delete?
    public void updatePropertiez(Map<String, String> bridgeProps) {
        BridgeBuilder thingBuilder = editThing();
        thingBuilder.withProperties(bridgeProps);
        updateThing(thingBuilder.build());
    }

    @Override
    public Collection<Class<? extends ThingHandlerService>> getServices() {
        return Set.of(HaywardDiscoveryService.class);
    }

    public BridgeHandler(HaywardDynamicStateDescriptionProvider stateDescriptionProvider, Bridge bridge) {
        super(bridge);
        this.stateDescriptionProvider = stateDescriptionProvider;
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
    }

    @Override
    public void initialize() {
        initializeFuture = scheduler.schedule(() -> {
            try {
                scheduledInitialize();
            } catch (UnknownHostException e) {
                logger.error("Initialization failed", e);
            }
        }, 1, TimeUnit.SECONDS);
    }

    @Override
    public void dispose() {
        clearPolling(initializeFuture);
        clearPolling(pollTelemetryFuture);
        clearPolling(pollAlarmsFuture);
        clearPolling(pollTelemetryResume);
        logger.trace("Hayward polling cancelled");
        super.dispose();
    }

    public void scheduledInitialize() throws UnknownHostException {
        haywardConfig = getConfigAs(HaywardConfig.class);

        try {
            udpClient = new UdpClient(haywardConfig.getEndpointUrl(), UDP_PORT);
            clearPolling(pollTelemetryFuture);
            clearPolling(pollAlarmsFuture);

            if (requestConfiguration().isEmpty() || !requestTelemetryData()) {
                updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                        "Unable to complete UDP handshake");
                clearPolling(pollTelemetryFuture);
                clearPolling(pollAlarmsFuture);
                commFailureCount = 50;
                initPolling(60, TELEMETRY_POLL_PERIOD);
                return;
            }
            getProperties();
            if (this.thing.getStatus() != ThingStatus.ONLINE) {
                updateStatus(ThingStatus.ONLINE);
            }

            logger.debug("Successfully opened connection to Hayward controller: {}", haywardConfig.getEndpointUrl());

            initPolling(0, TELEMETRY_POLL_PERIOD);
            logger.trace("Hayward Telemetry polling scheduled");

            if (ALARM_POLL_PERIOD > 0) {
                initAlarmPolling(1);
            }
        } catch (HaywardException e) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.HANDLER_INITIALIZING_ERROR,
                    "scheduledInitialize exception: " + e.getMessage());
            clearPolling(pollTelemetryFuture);
            clearPolling(pollAlarmsFuture);
            commFailureCount = 50;
            initPolling(60, TELEMETRY_POLL_PERIOD);
        }
    }

    private synchronized void initPolling(int initalDelay, int pollFrequency) {
        pollTelemetryFuture = scheduler.scheduleWithFixedDelay(() -> {
            try {
                if (commFailureCount >= 5) {
                    commFailureCount = 0;
                    clearPolling(pollTelemetryFuture);
                    clearPolling(pollAlarmsFuture);
                    initialize();
                    return;
                }
                if (!(requestTelemetryData())) {
                    commFailureCount++;
                    return;
                }
                updateStatus(ThingStatus.ONLINE);
            } catch (HaywardException e) {
                logger.debug("Hayward Connection thing: Exception during poll: {}", e.getMessage());
            }
        }, initalDelay, pollFrequency, TimeUnit.SECONDS);
    }

    private synchronized void initAlarmPolling(int initalDelay) {
        pollAlarmsFuture = scheduler.scheduleWithFixedDelay(() -> {
            try {
                getAlarmList();
            } catch (HaywardException e) {
                logger.debug("Hayward Connection thing: Exception during getAlarmList: {}", e.getMessage());
            }
        }, initalDelay, ALARM_POLL_PERIOD, TimeUnit.SECONDS);
    }

    private void clearPolling(@Nullable ScheduledFuture<?> pollJob) {
        if (pollJob != null) {
            pollJob.cancel(false);
        }
    }

    /**
     * Resets telemetry polling after a command is sent.
     * Fast polling starts 3s after command, lasts 30s, then reverts to 60s polling.
     */
    private synchronized void bumpPollingAfterCommand() {
        clearPolling(pollTelemetryFuture);
        clearPolling(pollTelemetryResume);

        // Start fast polling
        pollTelemetryFuture = scheduler.scheduleWithFixedDelay(() -> {
            try {
                requestTelemetryData();
            } catch (HaywardException e) {
                logger.debug("Exception during post-command telemetry poll: {}", e.getMessage());
            }
        }, POST_COMMAND_DELAY_SECONDS, TELEMETRY_POLL_PERIOD_FAST, TimeUnit.SECONDS);

        // Schedule revert back to normal polling
        pollTelemetryResume = scheduler.schedule(() -> {
            synchronized (BridgeHandler.this) {
                clearPolling(pollTelemetryFuture);
                initPolling(0, TELEMETRY_POLL_PERIOD);
                logger.trace("Telemetry polling reverted to normal rate");
            }
        }, POST_COMMAND_DURATION_SECONDS, TimeUnit.SECONDS);
    }

    public synchronized String requestConfiguration() throws HaywardException {
        String xmlRequest = CommandBuilder.buildRequestConfiguration();
        String xmlResponse = sendRequest(xmlRequest, MessageType.REQUEST_CONFIGURATION);

        if (xmlResponse.isEmpty()) {
            logger.debug("Hayward Connection thing: RequestConfiguration failed");
            throw new HaywardException("MSP configuration response empty");
        }

        setMspConfig(ConfigParser.parse(xmlResponse));
        logger.debug("Hayward Connection thing: RequestConfiguration successful");
        return xmlResponse;
    }

    public synchronized boolean requestTelemetryData() throws HaywardException {
        String xmlRequest = CommandBuilder.buildGetTelemetry();
        String xmlResponse = sendRequest(xmlRequest, MessageType.GET_TELEMETRY);

        if (xmlResponse.isEmpty()) {
            logger.debug("Hayward Connection thing: RequestTelemetryData failed");
            return false;
        }

        for (Thing thing : getThing().getThings()) {
            if (thing.getHandler() instanceof HaywardThingHandler) {
                HaywardThingHandler handler = (HaywardThingHandler) thing.getHandler();
                if (handler != null) {
                    handler.getTelemetry(xmlResponse);
                }
            }
        }
        return true;
    }

    // This is not working in mspVersion="R0501001"
    // TODO Linnette has a ticket in on this
    public synchronized boolean getAlarmList() throws HaywardException {
        String xmlRequest = CommandBuilder.buildGetAlarmList();
        String xmlResponse = sendRequest(xmlRequest, MessageType.GET_ALARM_LIST);

        if (xmlResponse.isEmpty()) {
            logger.debug("Hayward Connection thing: getAlarmList failed");
            throw new HaywardException("getAlarmList response empty");
        }

        logger.debug("Hayward Connection thing: getAlarmList successful");
        return true;

        /*
         *
         * for (Thing thing : getThing().getThings()) {
         * Map<String, String> properties = thing.getProperties();
         * if ("BACKYARD".equals(properties.get(BindingConstants.PROPERTY_TYPE))) {
         * BackyardHandler handler = (BackyardHandler) thing.getHandler();
         * if (handler != null) {
         * String systemID = properties.get(BindingConstants.PROPERTY_SYSTEM_ID);
         * if (systemID != null) {
         * return handler.getAlarmList(systemID);
         * }
         * }
         * }
         * }
         * return false;
         */
    }

    @Nullable
    Thing getThingForType(TypeToRequest type, int num) {
        for (Thing thing : getThing().getThings()) {
            Map<String, String> properties = thing.getProperties();
            if (Integer.toString(num).equals(properties.get(BindingConstants.PROPERTY_SYSTEM_ID))) {
                if (type.toString().equals(properties.get(BindingConstants.PROPERTY_TYPE))) {
                    return thing;
                }
            }
        }
        return null;
    }

    public void getProperties() {
        if (getMspConfig() != null) {
            List<org.openhab.binding.haywardomnilogiclocal.internal.config.SystemConfig> systems = getMspConfig()
                    .getSystems();
            Map<String, String> bridgeProps = new HashMap<>();
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_VSPSPEEDFORMAT,
                    systems.get(0).getMspVspSpeedFormat());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_TIMEFORMAT,
                    systems.get(0).getMspTimeFormat());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_TIMEZONE, systems.get(0).getTimeZone());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_DST, systems.get(0).getDst());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_INTERNETTIME,
                    systems.get(0).getInternetTime());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_UNITS, systems.get(0).getUnits());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_CHLORDISPLAY,
                    systems.get(0).getMspChlorDisplay());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_LANGUAGE, systems.get(0).getMspLanguage());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_UIDISPLAYMODE,
                    systems.get(0).getUiDisplayMode());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_UIMOODCOLORENABLED,
                    systems.get(0).getUiMoodColorEnabled());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_UIHEATERSIMPLEMODE,
                    systems.get(0).getUiHeaterSimpleMode());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_UIFILTERSIMPLEMODE,
                    systems.get(0).getUiFilterSimpleMode());
            putStrStrIfNotNull(bridgeProps, BindingConstants.PROPERTY_BRIDGE_UILIGHTSSIMPLEMODE,
                    systems.get(0).getUiLightsSimpleMode());

            BridgeBuilder bridgeBuilder = editThing();
            bridgeBuilder.withProperties(bridgeProps);
            updateThing(bridgeBuilder.build());
        }
    }

    public synchronized String sendRequest(String xmlRequest, MessageType msgType) throws HaywardException {
        // Any non-polling request is treated as a command and bumps polling
        if (msgType != MessageType.GET_TELEMETRY && msgType != MessageType.GET_ALARM_LIST
                && msgType != MessageType.REQUEST_CONFIGURATION) {
            bumpPollingAfterCommand();
        }

        // TODO
        // ---------- DEBUG XML OVERRIDE (MULTI-MESSAGE) ----------
        boolean debug = false;
        if (debug) {
            @Nullable
            String debugFile = null;
            if (msgType == MessageType.REQUEST_CONFIGURATION) {
                debugFile = "C:\\Users\\Controls\\Desktop\\Hayward\\Hayward Local User Data\\Phil\\requestConfiguration.txt";
            } else if (msgType == MessageType.GET_TELEMETRY) {
                debugFile = "C:\\Users\\Controls\\Desktop\\Hayward\\Hayward Local User Data\\Phil\\getTelemetry.txt";
            } else if (msgType == MessageType.GET_ALARM_LIST) {
                debugFile = "C:\\Users\\Controls\\Desktop\\Hayward\\Hayward Local User Data\\Phil\\getAlarms.txt";
            }

            if (debugFile != null) {
                try {
                    String xml = Files.readString(Path.of(debugFile), StandardCharsets.UTF_8);
                    logger.warn("DEBUG: Returning XML from {} for {}", debugFile, msgType);
                    return xml;
                } catch (IOException e) {
                    throw new HaywardException("Failed to read debug XML for " + msgType + ": " + e.getMessage());
                }
            }
        }
        // ---------- END DEBUG OVERRIDE ----------

        if (logger.isTraceEnabled()) {
            logger.trace("Hayward Connection thing: {} Hayward UDP command:\r{}", getCallingMethod(), xmlRequest);
        } else if (logger.isDebugEnabled()) {
            logger.debug("Hayward Connection thing: {}", getCallingMethod());
        }

        if (udpClient == null) {
            throw new HaywardException("UDP client not initialised");
        }

        try {
            UdpMessage response = udpClient.send(msgType, xmlRequest);
            if (logger.isTraceEnabled()) {
                if (!response.getXml().isEmpty()) {
                    logger.trace("Hayward Connection thing: {} Hayward UDP command Response:\r{}", getCallingMethod(),
                            response.getXml());
                }
            }
            return response.getXml();
        } catch (IOException e) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                    "UDP communication error: " + e.getMessage());
            logger.error("UDP communication error: {}", e.getMessage());
            return "";
        }
    }

    private String getCallingMethod() {
        StackTraceElement[] stacktrace = Thread.currentThread().getStackTrace();
        StackTraceElement e = stacktrace[3];
        return e.getMethodName();
    }

    void updateChannelStateDescriptionFragment(Channel channel, StateDescriptionFragment descriptionFragment) {
        ChannelUID channelId = channel.getUID();
        stateDescriptionProvider.setStateDescriptionFragment(channelId, descriptionFragment);
    }

    public void putStrStrIfNotNull(Map<String, String> properties, String key, @Nullable String value) {
        if (value != null) {
            properties.put(key, value);
        }
    }

    public int convertCommand(Command command) {
        if (command == OnOffType.ON) {
            return 1;
        } else {
            return 0;
        }
    }

    public @Nullable MspConfig getMspConfig() {
        return mspConfig;
    }

    public void setMspConfig(@Nullable MspConfig mspConfig) {
        this.mspConfig = mspConfig;
    }

    public HaywardConfig getBridgeHaywardConfig() {
        return haywardConfig;
    }

    public String getUnits() {
        return units;
    }

    public void setUnits(String units) {
        this.units = units;
    }
}
