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
package org.openhab.binding.haywardomnilogiclocal.internal.telemetry;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

import com.thoughtworks.xstream.annotations.XStreamAlias;
import com.thoughtworks.xstream.annotations.XStreamAsAttribute;

/**
 * Representation of a Pump element.
 *
 * @author Matt Myers - Initial contribution
 */
@NonNullByDefault
@XStreamAlias("Pump")
public class Pump {
    @XStreamAsAttribute
    @XStreamAlias("systemId")
    private @Nullable String systemId;

    @XStreamAsAttribute
    @XStreamAlias("pumpSpeed")
    private @Nullable String pumpSpeed;

    @XStreamAsAttribute
    @XStreamAlias("pumpState")
    private @Nullable String pumpState;

    @XStreamAsAttribute
    @XStreamAlias("lastSpeed")
    private @Nullable String lastSpeed;

    @XStreamAsAttribute
    @XStreamAlias("whyOn")
    private @Nullable String whyOn;

    public @Nullable String getSystemId() {
        return systemId;
    }

    public @Nullable String getSpeed() {
        return pumpSpeed;
    }

    public @Nullable String getState() {
        return pumpState;
    }

    public @Nullable String getLastSpeed() {
        return lastSpeed;
    }

    public @Nullable String getWhyOn() {
        return whyOn;
    }
}
