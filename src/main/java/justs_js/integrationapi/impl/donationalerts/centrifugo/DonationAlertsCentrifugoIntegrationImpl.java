package justs_js.integrationapi.impl.donationalerts.centrifugo;

import com.google.gson.*;
import justs_js.integrationapi.api.ApiConfig;
import justs_js.integrationapi.api.ApiIntegration;
import justs_js.integrationapi.api.exception.InvalidTokenException;
import justs_js.integrationapi.api.util.UrlBuilder;
import justs_js.integrationapi.impl.donationalerts.centrifugo.event.DonationAlertsCentrifugoEvent;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
* This class uses Centrifugo as a transport
* That means you can not obtain notifications for such events as YouTube subscription, Boosty gift, etc.
* The only possible types are DonationAlerts Donation, DonationAlerts Goal updates and DonationAlerts Poll updates.
* If you want to use other notifications, consider {@link justs_js.integrationapi.impl.donationalerts.socketio.DonationAlertsIntegrationImpl DonationAlertsIntegrationImpl}
*
* <p>Note: the widget token exchange ({@code /token/widget}) is not part of the documented DA API;
* only the Centrifugo part (channels, {@code /centrifuge/subscribe}) is documented.
* */
public class DonationAlertsCentrifugoIntegrationImpl extends ApiIntegration<DonationAlertsCentrifugoEvent>  {
    private static final String BACKUP_API_URL = "https://www.donationalerts.com/api/v1";
    private static final String BACKUP_WSS_URL = "wss://centrifugo.donationalerts.com/connection/websocket";
    private static final String BACKUP_SUB_URL = "/centrifuge/subscribe";

    /** Channel prefixes from the DA API docs: goals and polls are NOT in the $alerts namespace. */
    private static final Map<String, String> CHANNEL_PREFIXES = Map.of(
            "donation", "$alerts:donation_",
            "goal", "$goals:goal_",
            "poll", "$polls:poll_"
    );

    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_RECONNECT_DELAY_SEC = 60;
    private static final int CONNECT_COMMAND_ID = 1;

    public DonationAlertsCentrifugoIntegrationImpl(ApiConfig config) {
        super(config, DonationAlertsCentrifugoEventTypes.getInstance().getRegisteredClasses());

        this.widgetStaticToken = config.getAuthParams("token");
        this.apiUrl = config.getApiParams("api_url", BACKUP_API_URL);
        this.socketUrl = config.getApiParams("wss_url", BACKUP_WSS_URL);
        this.subscribeUrl = config.getApiParams("sub_url", BACKUP_SUB_URL);
    }

    private final String widgetStaticToken;
    private volatile String widgetAPIJWT;
    private volatile String centrifugoJWT;
    private volatile String centrifugoClientUUID;
    private volatile int userId;
    private final String socketUrl;
    private final String apiUrl;
    private final String subscribeUrl;

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build();
    private final Object socketLock = new Object();
    private final AtomicInteger commandId = new AtomicInteger(CONNECT_COMMAND_ID);
    private final Map<Integer, String> pendingSubscriptions = new HashMap<>(); // guarded by socketLock

    private ScheduledExecutorService scheduler;
    private DASocketClient webSocketClient;   // guarded by socketLock
    private ScheduledFuture<?> pendingReconnect; // guarded by socketLock
    private int reconnectAttempts;              // guarded by socketLock

    @Override
    protected void onInit() throws InvalidTokenException, IOException, InterruptedException {
        if (!isTokenValid()) {
            throw new InvalidTokenException("Token is invalid");
        }
        fetchTokens();
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "da-centrifugo-" + getConfig().getApiName());
            t.setDaemon(true);
            return t;
        });
    }

    private boolean isTokenValid() {
        return widgetStaticToken != null && !widgetStaticToken.isBlank();
    }

    private void fetchTokens() throws IOException, InterruptedException {
        fetchWidgetAPIToken();
        fetchCentrifugoData();
    }

    @Override
    protected void connect() {
        synchronized (socketLock) {
            reconnectAttempts = 0;
            openSocket();
        }
    }

    /** Caller holds socketLock. */
    private void openSocket() {
        commandId.set(CONNECT_COMMAND_ID);
        pendingSubscriptions.clear();
        webSocketClient = new DASocketClient(URI.create(socketUrl));
        webSocketClient.connect();
    }

    @Override
    protected void disconnect() {
        synchronized (socketLock) {
            if (pendingReconnect != null) pendingReconnect.cancel(false);
            retire(webSocketClient);
            webSocketClient = null;
        }
    }

    @Override
    protected void onShutdown() {
        if (scheduler != null) scheduler.shutdownNow();
    }

    private static void retire(DASocketClient client) {
        if (client == null) return;
        client.retired = true;
        client.close();
    }

    /** Before 1.4 a dropped socket was never re-opened: the integration stayed "running" but deaf. */
    private void scheduleReconnect(String reason) {
        synchronized (socketLock) {
            if (!isActive() || scheduler == null || scheduler.isShutdown()) return;
            if (pendingReconnect != null && !pendingReconnect.isDone()) return;
            retire(webSocketClient);
            webSocketClient = null;
            long delay = Math.min(MAX_RECONNECT_DELAY_SEC, 1L << Math.min(reconnectAttempts, 6));
            reconnectAttempts++;
            LOGGER.warn("[{}] DonationAlerts Centrifugo connection lost ({}), reconnecting in {}s",
                    getConfig().getApiName(), reason, delay);
            pendingReconnect = scheduler.schedule(() -> {
                try {
                    fetchTokens(); // connection token and client id are per connection
                } catch (Exception e) {
                    handleError(e);
                    synchronized (socketLock) {
                        pendingReconnect = null;
                    }
                    scheduleReconnect("token refresh failed");
                    return;
                }
                synchronized (socketLock) {
                    if (isActive()) openSocket();
                }
            }, delay, TimeUnit.SECONDS);
        }
    }

    private void fetchWidgetAPIToken() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(new UrlBuilder(this.apiUrl + "/token/widget").withParam("token", widgetStaticToken).build()))
                .timeout(HTTP_TIMEOUT)
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        JsonObject jsonResponse;
        try {
            jsonResponse = JsonParser.parseString(response.body()).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("DA /token/widget returned HTTP " + response.statusCode() + " non-JSON body", e);
        }

        if (response.statusCode() != 200 || (jsonResponse.has("success") && !jsonResponse.get("success").getAsBoolean())) {
            LOGGER.warn("Failed to fetch widgetJWT token.");
            if (jsonResponse.has("message")) {
                throw new InvalidTokenException(jsonResponse.get("message").getAsString());
            } else {
                throw new InvalidTokenException(response.body());
            }
        }

        this.widgetAPIJWT = jsonResponse.getAsJsonObject("data").get("token").getAsString();
    }

    private void fetchCentrifugoData() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(this.apiUrl + "/user/widget"))
                .timeout(HTTP_TIMEOUT)
                .header("Authorization", "Bearer " + this.widgetAPIJWT)
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            LOGGER.warn("Failed to fetch Centrifugo data.");
            throw new InvalidTokenException(response.body());
        }

        JsonObject data = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("data");
        this.userId = data.get("id").getAsInt();
        this.centrifugoJWT = data.get("socket_connection_token").getAsString();
    }

    private void subscribeToPrivateChannels(DASocketClient client) throws IOException, InterruptedException {
        JsonArray channels = new JsonArray();
        DonationAlertsCentrifugoEventTypes types = DonationAlertsCentrifugoEventTypes.getInstance();
        boolean filter = !getConfig().getEnabledEvents().isEmpty();
        for (String eventType : types.getRegisteredTypes()) {
            if (filter && !getConfig().isEventEnabled(types.get(eventType))) continue;
            String prefix = CHANNEL_PREFIXES.getOrDefault(eventType, "$alerts:" + eventType + "_");
            channels.add(prefix + this.userId);
        }
        if (channels.isEmpty()) return;

        JsonObject subscription = new JsonObject();
        subscription.addProperty("client", this.centrifugoClientUUID);
        subscription.add("channels", channels);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(this.apiUrl + this.subscribeUrl))
                .timeout(HTTP_TIMEOUT)
                .header("Authorization", "Bearer " + this.widgetAPIJWT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(subscription.toString()))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            LOGGER.warn("Failed to obtain centrifugo channel tokens.");
            throw new InvalidTokenException("HTTP " + response.statusCode() + " " + response.body());
        }

        JsonArray channelsResponse = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonArray("channels");
        synchronized (socketLock) {
            if (client != webSocketClient || client.retired) return;
            for (JsonElement element : channelsResponse) {
                JsonObject ch = element.getAsJsonObject();
                int id = commandId.incrementAndGet(); // unique id per command (was always 2)
                pendingSubscriptions.put(id, ch.get("channel").getAsString());

                JsonObject params = new JsonObject();
                params.addProperty("channel", ch.get("channel").getAsString());
                params.addProperty("token", ch.get("token").getAsString());
                JsonObject wssRequest = new JsonObject();
                wssRequest.addProperty("id", id);
                wssRequest.addProperty("method", 1); // SUBSCRIBE
                wssRequest.add("params", params);
                client.send(wssRequest.toString());
            }
        }
    }

    private void handleReply(DASocketClient client, JsonObject message) {
        int id = message.get("id").getAsInt();
        if (message.has("error")) {
            String channel;
            synchronized (socketLock) {
                channel = pendingSubscriptions.remove(id);
            }
            // Subscription errors were silently ignored before.
            handleError(new IllegalStateException("Centrifugo command " + id
                    + (channel == null ? "" : " (subscribe " + channel + ")") + " failed: " + message.get("error")));
            if (id == CONNECT_COMMAND_ID) scheduleReconnect("connect rejected");
            return;
        }
        if (id == CONNECT_COMMAND_ID) {
            handleClientUUIDMessage(client, message);
        } else {
            synchronized (socketLock) {
                pendingSubscriptions.remove(id);
            }
        }
    }

    private void handleNotificationWebsocketMessage(JsonObject message) {
        JsonObject result = message.getAsJsonObject("result");
        if (result == null) return;
        if (result.has("type")) {
            LOGGER.debug("\"type\" message: {}", message);
            return;
        }
        JsonElement channelElement = result.get("channel");
        if (channelElement == null) return;
        String channel = channelElement.getAsString();
        // "$goals:goal_123" -> "goal"
        String afterNamespace = channel.substring(channel.indexOf(':') + 1);
        int underscore = afterNamespace.lastIndexOf('_');
        String type = underscore < 0 ? afterNamespace : afterNamespace.substring(0, underscore);

        Class<? extends DonationAlertsCentrifugoEvent> eventClass = DonationAlertsCentrifugoEventTypes.getInstance().get(type);
        if (eventClass == null) {
            // This event type was not registered
            return;
        }

        JsonObject event = result.getAsJsonObject("data").getAsJsonObject("data");

        try {
            DonationAlertsCentrifugoEvent eventInstance = eventClass
                    .getDeclaredConstructor(String.class, String.class, JsonObject.class)
                    .newInstance(UUID.randomUUID().toString(), getConfig().getApiName(), event);
            publishEvent(eventInstance);
        } catch (InvocationTargetException e) {
            handleError(new IllegalStateException("Cannot parse DA " + type + ": " + e.getCause() + "; payload=" + event, e.getCause()));
        } catch (ReflectiveOperationException e) {
            handleError(e);
        }
    }

    private void handleClientUUIDMessage(DASocketClient client, JsonObject message) {
        JsonObject result = message.getAsJsonObject("result");
        this.centrifugoClientUUID = result.get("client").getAsString();
        synchronized (socketLock) {
            reconnectAttempts = 0;
        }
        // HTTP call: run it off the socket thread so pings/messages keep flowing.
        scheduler.execute(() -> {
            try {
                subscribeToPrivateChannels(client);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                // Was logged without the cause before.
                handleError(new IllegalStateException("Could not subscribe to private channels: " + e, e));
            }
        });
    }

    private class DASocketClient extends WebSocketClient {
        volatile boolean retired;

        public DASocketClient(URI serverUri) { super(serverUri); }

        @Override
        public void onOpen(ServerHandshake handshakedata) {
            JsonObject request = new JsonObject();
            request.addProperty("id", CONNECT_COMMAND_ID);
            JsonObject params = new JsonObject();
            params.addProperty("token", centrifugoJWT);
            request.add("params", params);
            this.send(request.toString());
        }

        @Override
        public void onClose(int code, String reason, boolean remote) {
            if (retired || !isActive()) return;
            boolean current;
            synchronized (socketLock) {
                current = this == webSocketClient;
            }
            if (current) scheduleReconnect("close " + code + (reason == null || reason.isEmpty() ? "" : " " + reason));
        }

        @Override
        public void onError(Exception ex) {
            if (!retired) handleError(ex); // was an empty method: errors vanished
        }

        @Override
        public void onMessage(String frame) {
            if (retired) return;
            // Centrifugo may batch several JSON replies into one frame, separated by '\n'.
            for (String line : frame.split("\n")) {
                if (line.isBlank()) continue;
                try {
                    handleMessage(line);
                } catch (Exception ex) {
                    handleError(ex);
                }
            }
        }

        private void handleMessage(String jsonMessage) {
            JsonObject message = JsonParser.parseString(jsonMessage).getAsJsonObject();
            if (message.size() == 0) {
                // Centrifugo >= 3 server ping: answer with an empty pong, or the server drops us.
                this.send("{}");
                return;
            }
            if (message.has("id")) {
                handleReply(this, message);
                return;
            }
            handleNotificationWebsocketMessage(message);
        }
    }
}
