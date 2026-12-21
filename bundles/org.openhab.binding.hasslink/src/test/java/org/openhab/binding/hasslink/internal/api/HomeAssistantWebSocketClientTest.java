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
package org.openhab.binding.hasslink.internal.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.AbstractMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jetty.websocket.api.RemoteEndpoint;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.client.WebSocketClient;
import org.junit.jupiter.api.Test;
import org.openhab.binding.hasslink.internal.handler.HassLinkBridgeHandler;
import org.openhab.binding.hasslink.internal.handler.HassLinkDeviceHandler;
import org.openhab.core.io.net.http.WebSocketFactory;
import org.openhab.core.thing.Bridge;

import com.google.gson.JsonParser;

/**
 * Tests outgoing command sequencing for the Home Assistant WebSocket client.
 *
 * @author Jimmy Tanagra - Initial contribution
 */
class HomeAssistantWebSocketClientTest {

    private static final long TEST_TIMEOUT_SECONDS = 5;

    @Test
    void concurrentCommandsAreSentInIncreasingIdOrder() throws Exception {
        // 1. SETUP: Mock WebSocket session and client
        WebSocketClient wsClient = mock(WebSocketClient.class);
        HomeAssistantConnectionListener listener = mock(HomeAssistantConnectionListener.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        HomeAssistantWebSocketClient client = new HomeAssistantWebSocketClient(wsClient, "token", listener, scheduler);
        Session session = mock(Session.class);
        RemoteEndpoint remote = mock(RemoteEndpoint.class);
        when(session.getRemote()).thenReturn(remote);
        when(session.isOpen()).thenReturn(true);
        client.onWebSocketConnect(session);

        CountDownLatch firstSerializationStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstSerialization = new CountDownLatch(1);
        CountDownLatch secondCallStarted = new CountDownLatch(1);
        List<String> sentMessages = new CopyOnWriteArrayList<>();
        AtomicReference<Thread> firstCallingThread = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        // Create a custom map that acts as a synchronization trap.
        // When Gson serializes this map during the first command, it triggers entrySet(),
        // allowing us to freeze Thread 1 mid-execution to force an overlap with Thread 2.
        Map<String, Object> blockingData = new AbstractMap<>() {
            @Override
            public Set<Entry<String, Object>> entrySet() {
                if (Objects.equals(Thread.currentThread(), firstCallingThread.get())) {
                    firstSerializationStarted.countDown();
                    try {
                        if (!releaseFirstSerialization.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                            throw new AssertionError("Timed out waiting to release first command serialization");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Interrupted while waiting to release serialization", e);
                    }
                }
                return Map.<String, Object> of("value", 1).entrySet();
            }
        };
        doAnswer(invocation -> {
            sentMessages.add(invocation.getArgument(0));
            return null;
        }).when(remote).sendString(anyString());

        // 2. TRAP THREAD 1: Fire the first command which will freeze inside
        // Gson serialization due to our custom blockingData map.
        Thread first = new Thread(() -> {
            firstCallingThread.set(Thread.currentThread());
            try {
                client.callService("test", "first", null, blockingData).get(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (Throwable e) {
                failure.compareAndSet(null, e);
            }
        });
        Thread second = new Thread(() -> {
            secondCallStarted.countDown();
            try {
                client.callService("test", "second", null, Map.of()).get(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (Throwable e) {
                failure.compareAndSet(null, e);
            }
        });

        // 3. VERIFY THREAD 2 BLOCKS: Wait for Thread 1 to get stuck, start Thread 2,
        // and assert that Thread 2's state is genuinely BLOCKED by the client's lock.
        first.start();
        try {
            assertTrue(firstSerializationStarted.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            second.start();
            assertTrue(secondCallStarted.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(Thread.State.BLOCKED, awaitThreadState(second, Thread.State.BLOCKED, Thread.State.TERMINATED),
                    "The second command should wait while the first command is being serialized and sent");
        } finally {
            releaseFirstSerialization.countDown();
            first.join(TimeUnit.SECONDS.toMillis(TEST_TIMEOUT_SECONDS));
            if (second.getState() != Thread.State.NEW) {
                second.join(TimeUnit.SECONDS.toMillis(TEST_TIMEOUT_SECONDS));
            }
        }

        assertFalse(first.isAlive(), "First command thread did not finish");
        assertFalse(second.isAlive(), "Second command thread did not finish");
        assertNull(failure.get());
        assertEquals(List.of(1, 2), sentMessages.stream()
                .map(message -> JsonParser.parseString(message).getAsJsonObject().get("id").getAsInt()).toList());
    }

    @Test
    void compressedEventRemovesAttributeFromCacheUsingWireFrame() {
        HassLinkBridgeHandler bridgeHandler = new HassLinkBridgeHandler(mock(Bridge.class),
                mock(WebSocketFactory.class));
        HomeAssistantWebSocketClient client = new HomeAssistantWebSocketClient(mock(WebSocketClient.class), "token",
                bridgeHandler, mock(ScheduledExecutorService.class));
        HassLinkDeviceHandler deviceHandler = mock(HassLinkDeviceHandler.class);
        when(deviceHandler.getRequiredEntityIds()).thenReturn(Set.of("sensor.test"));
        bridgeHandler.registerDeviceHandler(deviceHandler);
        List<String> sentMessages = connect(client);
        client.updateEntitySubscriptions(Set.of("sensor.test"), 1);
        int subscriptionId = JsonParser.parseString(sentMessages.getLast()).getAsJsonObject().get("id").getAsInt();

        client.onWebSocketText(
                """
                        {"type":"event","id":%d,"event":{"a":{"sensor.test":{"s":"on","a":{"source":"mqtt","friendly_name":"Test"}}}}}
                        """
                        .formatted(subscriptionId));
        client.onWebSocketText("""
                {"type":"event","id":%d,"event":{"c":{"sensor.test":{"-":{"a":["source"]}}}}}
                """.formatted(subscriptionId));
        client.onWebSocketText("""
                {"type":"event","id":%d,"event":{"c":{"sensor.test":{"+":{"s":"off"}}}}}
                """.formatted(subscriptionId));

        var cachedState = bridgeHandler.getCachedEntityState("sensor.test");
        assertNotNull(cachedState);
        assertEquals("off", cachedState.state());
        assertEquals(Set.of("friendly_name"), cachedState.attributes().keySet());
    }

    @Test
    void subscribesToAndRoutesWeatherForecastEventsBySubscriptionId() throws Exception {
        WebSocketClient wsClient = mock(WebSocketClient.class);
        HomeAssistantConnectionListener listener = mock(HomeAssistantConnectionListener.class);
        HomeAssistantWebSocketClient client = new HomeAssistantWebSocketClient(wsClient, "token", listener,
                mock(ScheduledExecutorService.class));
        Session session = mock(Session.class);
        RemoteEndpoint remote = mock(RemoteEndpoint.class);
        when(session.getRemote()).thenReturn(remote);
        when(session.isOpen()).thenReturn(true);
        client.onWebSocketConnect(session);
        List<String> sentMessages = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            sentMessages.add(invocation.getArgument(0));
            return null;
        }).when(remote).sendString(anyString());

        client.updateWeatherForecastSubscriptions(Map.of("weather.demo", Set.of("daily")));

        var command = JsonParser.parseString(sentMessages.getFirst()).getAsJsonObject();
        int subscriptionId = command.get("id").getAsInt();
        assertEquals("weather/subscribe_forecast", command.get("type").getAsString());
        assertEquals("weather.demo", command.get("entity_id").getAsString());
        assertEquals("daily", command.get("forecast_type").getAsString());

        client.onWebSocketText("""
                {"type":"result","id":%d,"success":true,"result":null}
                """.formatted(subscriptionId));
        client.onWebSocketText(
                """
                        {"type":"event","id":%d,"event":{"type":"daily","forecast":[{"datetime":"2026-10-18T12:00:00+00:00","temperature":18.5}]}}
                        """
                        .formatted(subscriptionId));

        verify(listener).onWeatherForecast(eq("weather.demo"), eq("daily"), anyList());
    }

    private Thread.State awaitThreadState(Thread thread, Thread.State expected, Thread.State alternative) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TEST_TIMEOUT_SECONDS);
        Thread.State state;
        do {
            state = thread.getState();
            if (state == expected || state == alternative) {
                return state;
            }
            Thread.yield();
        } while (System.nanoTime() < deadline);
        return state;
    }

    @Test
    void routesOnlyEventsOfTheActiveEntitySubscription() {
        HomeAssistantConnectionListener listener = mock(HomeAssistantConnectionListener.class);
        HomeAssistantWebSocketClient client = new HomeAssistantWebSocketClient(mock(WebSocketClient.class), "token",
                listener, mock(ScheduledExecutorService.class));
        List<String> sentMessages = connect(client);
        client.updateEntitySubscriptions(Set.of("sensor.old"), 1);
        int oldId = JsonParser.parseString(sentMessages.getLast()).getAsJsonObject().get("id").getAsInt();
        client.updateEntitySubscriptions(Set.of("sensor.old", "sensor.new"), 2);
        int newId = JsonParser.parseString(sentMessages.getLast()).getAsJsonObject().get("id").getAsInt();

        // a snapshot of the replaced subscription that was already in flight
        client.onWebSocketText("""
                {"type":"event","id":%d,"event":{"a":{"sensor.old":{"s":"on"}}}}
                """.formatted(oldId));
        verify(listener, never()).onInitialEntityStates(anyLong(), any());
        verify(listener, never()).onCompressedEvent(any());

        client.onWebSocketText("""
                {"type":"event","id":%d,"event":{"a":{"sensor.old":{"s":"on"}}}}
                """.formatted(newId));
        client.onWebSocketText("""
                {"type":"event","id":%d,"event":{"a":{"sensor.new":{"s":"off"}}}}
                """.formatted(newId));
        verify(listener).onInitialEntityStates(eq(2L), any());
        verify(listener).onCompressedEvent(any());
    }

    @Test
    void appliesOnlyNewerEntitySubscriptionRequests() {
        HomeAssistantConnectionListener listener = mock(HomeAssistantConnectionListener.class);
        HomeAssistantWebSocketClient client = new HomeAssistantWebSocketClient(mock(WebSocketClient.class), "token",
                listener, mock(ScheduledExecutorService.class));
        List<String> sentMessages = connect(client);
        client.updateEntitySubscriptions(Set.of("sensor.first"), 3);
        int sentCount = sentMessages.size();

        // an older request arriving late, and a repeated one, change nothing
        client.updateEntitySubscriptions(Set.of("sensor.second"), 2);
        client.updateEntitySubscriptions(Set.of("sensor.first"), 3);
        assertEquals(sentCount, sentMessages.size());

        // a newer request for the same entities resubscribes, to get its own initial snapshot
        client.updateEntitySubscriptions(Set.of("sensor.first"), 4);
        int newId = JsonParser.parseString(sentMessages.getLast()).getAsJsonObject().get("id").getAsInt();
        assertEquals(sentCount + 2, sentMessages.size());
        client.onWebSocketText("""
                {"type":"event","id":%d,"event":{"a":{"sensor.first":{"s":"on"}}}}
                """.formatted(newId));
        verify(listener).onInitialEntityStates(eq(4L), any());
    }

    private static List<String> connect(HomeAssistantWebSocketClient client) {
        Session session = mock(Session.class);
        RemoteEndpoint remote = mock(RemoteEndpoint.class);
        when(session.getRemote()).thenReturn(remote);
        when(session.isOpen()).thenReturn(true);
        List<String> sentMessages = new CopyOnWriteArrayList<>();
        try {
            doAnswer(invocation -> {
                sentMessages.add(invocation.getArgument(0));
                return null;
            }).when(remote).sendString(anyString());
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        client.onWebSocketConnect(session);
        return sentMessages;
    }
}
