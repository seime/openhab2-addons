/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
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
package org.openhab.binding.hasslink.internal.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.binding.hasslink.internal.api.dto.CompressedEntityState;
import org.openhab.binding.hasslink.internal.api.dto.EntityStateCompressedEvent;
import org.openhab.core.io.net.http.WebSocketFactory;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.binding.ThingHandlerCallback;

/**
 * Tests for {@link HassLinkBridgeHandler}.
 *
 * @author Arne Seime - Initial contribution
 */
@NonNullByDefault
class HassLinkBridgeHandlerTest {

    @Test
    void cachesWholeSnapshotBeforeDispatchingIt() {
        Bridge bridge = mock(Bridge.class);
        when(bridge.getProperties()).thenReturn(Map.of());
        HassLinkBridgeHandler handler = new HassLinkBridgeHandler(bridge, mock(WebSocketFactory.class));
        handler.setCallback(mock(ThingHandlerCallback.class));

        HassLinkDeviceHandler deviceHandler = mock(HassLinkDeviceHandler.class);
        when(deviceHandler.getRequiredEntityIds()).thenReturn(Set.of("sensor.first", "sensor.second"));
        List<Boolean> allCachedAtDispatch = new ArrayList<>();
        doAnswer(invocation -> {
            allCachedAtDispatch.add(handler.getCachedEntityState("sensor.first") != null
                    && handler.getCachedEntityState("sensor.second") != null);
            return null;
        }).when(deviceHandler).onEntityStateSnapshot(any());
        handler.registerDeviceHandler(deviceHandler);

        Map<String, CompressedEntityState> snapshot = new LinkedHashMap<>();
        snapshot.put("sensor.first", unavailable());
        snapshot.put("sensor.second", unavailable());
        EntityStateCompressedEvent event = new EntityStateCompressedEvent();
        event.a = snapshot;
        handler.onCompressedEvent(event);

        assertEquals(List.of(true, true), allCachedAtDispatch);
    }

    private static CompressedEntityState unavailable() {
        CompressedEntityState state = new CompressedEntityState();
        state.state = "unavailable";
        return state;
    }
}
