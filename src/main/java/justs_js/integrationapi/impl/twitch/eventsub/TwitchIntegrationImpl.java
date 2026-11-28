package justs_js.integrationapi.impl.twitch.eventsub;

import com.google.gson.*;
import justs_js.integrationapi.api.ApiConfig;
import justs_js.integrationapi.api.ApiIntegration;
import justs_js.integrationapi.api.exception.InvalidTokenException;
import justs_js.integrationapi.api.util.UrlBuilder;
import justs_js.integrationapi.impl.twitch.eventsub.event.TwitchEvent;
import justs_js.integrationapi.impl.twitch.eventsub.event.TwitchIntegrationRefreshTokenEvent;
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

/**
 * Twitch EventSub over WebSocket.
 *
 * <p>Auth params: {@code clientId}, {@code clientSecret}, {@code accessToken}, {@code refreshToken}.
 *
 * <p>Api params:
 * <ul>
 *   <li>{@code <subscription type>} — JSON condition, e.g. {@code channel.follow -> {"broadcaster_user_id":"1","moderator_user_id":"1"}};</li>
 *   <li>{@code broadcaster_user_id} — if set, conditions that are not given explicitly are built from it;</li>
 *   <li>{@code <subscription type>#version} — overrides the subscription version;</li>
 *   <li>{@code keepalive_timeout_seconds} — 10..600;</li>
 *   <li>{@code wss_url}, {@code eventsub_url}, {@code validate_url}, {@code token_url} — for the Twitch CLI mock server.</li>
 * </ul>
 */
public class TwitchIntegrationImpl extends ApiIntegration<TwitchEvent> {
    private static final String DEFAULT_WSS_URL = "wss://eventsub.wss.twitch.tv/ws";
    private static final String DEFAULT_VALIDATE_TOKEN_URL = "https://id.twitch.tv/oauth2/validate";
    private static final String DEFAULT_TOKEN_URL = "https://id.twitch.tv/oauth2/token";
    private static final String DEFAULT_EVENTSUB_URL = "https://api.twitch.tv/helix/eventsub/subscriptions";

    /** Versions differing from "1". channel.follow v1 no longer exists. */
    private static final Map<String, String> SUBSCRIPTION_VERSIONS = Map.of("channel.follow", "2");

    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);
    private static final long TOKEN_VALIDATE_PERIOD_MIN = 55; // Twitch asks to validate tokens hourly
    private static final int MAX_RECONNECT_DELAY_SEC = 60;
    private static final int DEDUPE_CAPACITY = 512;

    private final String clientId;
    private final String clientSecret;
    private volatile String accessToken;
    private volatile String refreshToken;

    private final String wssUrl;
    private final String eventSubUrl;
    private final String validateUrl;
    private final String tokenUrl;

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build();
    private final Object tokenLock = new Object();
    private final Object socketLock = new Object();

    private ScheduledExecutorService scheduler;
    private TwitchWebSocketClient activeClient;      // guarded by socketLock
    private TwitchWebSocketClient reconnectClient;   // guarded by socketLock; new socket during session_reconnect
    private ScheduledFuture<?> pendingReconnect;     // guarded by socketLock
    private int reconnectAttempts;                   // guarded by socketLock
    private volatile String sessionId;
    private volatile long lastMessageAtMillis;
    private volatile int keepaliveTimeoutSec = 10;

    private final Set<String> seenMessageIds = Collections.newSetFromMap(new LinkedHashMap<>(DEDUPE_CAPACITY, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > DEDUPE_CAPACITY;
        }
    });

    public TwitchIntegrationImpl(ApiConfig config) {
        super(config, TwitchEventTypes.getInstance().getRegisteredClasses());

        this.clientId = config.getAuthParams("clientId");
        this.clientSecret = config.getAuthParams("clientSecret");
        this.accessToken = config.getAuthParams("accessToken");
        this.refreshToken = config.getAuthParams("refreshToken");

        String keepalive = config.getApiParams("keepalive_timeout_seconds");
        String baseWss = config.getApiParams("wss_url", DEFAULT_WSS_URL);
        this.wssUrl = keepalive == null ? baseWss
                : new UrlBuilder(baseWss).withParam("keepalive_timeout_seconds", keepalive).build();
        this.eventSubUrl = config.getApiParams("eventsub_url", DEFAULT_EVENTSUB_URL);
        this.validateUrl = config.getApiParams("validate_url", DEFAULT_VALIDATE_TOKEN_URL);
        this.tokenUrl = config.getApiParams("token_url", DEFAULT_TOKEN_URL);
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onInit() throws InvalidTokenException, IOException, InterruptedException {
        if (clientId == null || clientId.isBlank()) {
            throw new InvalidTokenException("clientId is not set");
        }
        if (!isAccessTokenValid()) {
            refreshTokens();
            if (!isAccessTokenValid()) {
                throw new InvalidTokenException("Token pair is invalid");
            }
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "twitch-eventsub-" + getConfig().getApiName());
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::checkKeepalive, 5, 5, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::revalidateToken,
                TOKEN_VALIDATE_PERIOD_MIN, TOKEN_VALIDATE_PERIOD_MIN, TimeUnit.MINUTES);
    }

    @Override
    protected void connect() {
        synchronized (socketLock) {
            reconnectAttempts = 0;
            openNewSession();
        }
    }

    @Override
    protected void disconnect() {
        synchronized (socketLock) {
            if (pendingReconnect != null) pendingReconnect.cancel(false);
            retire(activeClient);
            retire(reconnectClient);
            activeClient = null;
            reconnectClient = null;
        }
    }

    @Override
    protected void onShutdown() {
        if (scheduler != null) scheduler.shutdownNow();
        sessionId = null;
        getContext().setSessionData("session_id", null);
        synchronized (seenMessageIds) {
            seenMessageIds.clear();
        }
    }

    /** Caller holds socketLock. */
    private void openNewSession() {
        sessionId = null;
        lastMessageAtMillis = System.currentTimeMillis();
        activeClient = new TwitchWebSocketClient(URI.create(wssUrl), false);
        activeClient.connect();
    }

    /** Closes a socket so that its onClose does not trigger a reconnect. */
    private static void retire(TwitchWebSocketClient client) {
        if (client == null) return;
        client.retired = true;
        client.close();
    }

    private void scheduleReconnect(String reason) {
        synchronized (socketLock) {
            if (!isActive() || scheduler == null || scheduler.isShutdown()) return;
            if (pendingReconnect != null && !pendingReconnect.isDone()) return;
            retire(activeClient);
            retire(reconnectClient);
            activeClient = null;
            reconnectClient = null;
            long delay = Math.min(MAX_RECONNECT_DELAY_SEC, 1L << Math.min(reconnectAttempts, 6));
            reconnectAttempts++;
            LOGGER.warn("[{}] Twitch EventSub connection lost ({}), reconnecting in {}s",
                    getConfig().getApiName(), reason, delay);
            pendingReconnect = scheduler.schedule(() -> {
                synchronized (socketLock) {
                    if (isActive()) openNewSession();
                }
            }, delay, TimeUnit.SECONDS);
        }
    }

    private void checkKeepalive() {
        try {
            if (sessionId == null) {
                // No welcome yet: give the handshake 30 s.
                if (System.currentTimeMillis() - lastMessageAtMillis > 30_000) scheduleReconnect("no welcome message");
                return;
            }
            long silence = System.currentTimeMillis() - lastMessageAtMillis;
            if (silence > (keepaliveTimeoutSec + 5) * 1000L) {
                scheduleReconnect("no keepalive for " + silence / 1000 + "s");
            }
        } catch (Throwable t) {
            handleError(t);
        }
    }

    private void revalidateToken() {
        try {
            if (!isAccessTokenValid()) refreshTokens();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            handleError(e);
        }
    }

    // ---------------------------------------------------------------- HTTP

    private boolean isAccessTokenValid() throws IOException, InterruptedException {
        String token = accessToken;
        if (token == null || token.isEmpty()) return false;
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(validateUrl))
                .timeout(HTTP_TIMEOUT)
                .header("Authorization", "OAuth " + token)
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200;
    }

    private void refreshTokens() throws IOException, InterruptedException, InvalidTokenException {
        synchronized (tokenLock) {
            if (refreshToken == null || refreshToken.isEmpty()) throw new InvalidTokenException("Invalid refresh token");
            Map<String, String> form = new LinkedHashMap<>();
            form.put("grant_type", "refresh_token");
            form.put("client_id", clientId);
            form.put("client_secret", clientSecret);
            form.put("refresh_token", refreshToken);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(tokenUrl))
                    .timeout(HTTP_TIMEOUT)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(UrlBuilder.encodeForm(form)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                LOGGER.warn("[{}] Failed to refresh Twitch tokens: HTTP {}", getConfig().getApiName(), response.statusCode());
                throw new InvalidTokenException("Token refresh failed: HTTP " + response.statusCode() + " " + response.body());
            }

            JsonObject jsonResponse = JsonParser.parseString(response.body()).getAsJsonObject();
            accessToken = jsonResponse.get("access_token").getAsString();
            if (jsonResponse.has("refresh_token") && !jsonResponse.get("refresh_token").isJsonNull()) {
                refreshToken = jsonResponse.get("refresh_token").getAsString();
            } else {
                jsonResponse.addProperty("refresh_token", refreshToken);
            }

            // Delivered now: ApiIntegration accepts events in the STARTING state too.
            publishEvent(new TwitchIntegrationRefreshTokenEvent(
                    UUID.randomUUID().toString(), getConfig().getApiName(), jsonResponse));
        }
    }

    private JsonObject buildCondition(String type) {
        String explicit = getConfig().getApiParams(type);
        if (explicit != null && !explicit.isBlank()) {
            return JsonParser.parseString(explicit).getAsJsonObject();
        }
        String broadcaster = getConfig().getApiParams("broadcaster_user_id");
        if (broadcaster == null || broadcaster.isBlank()) return null;
        JsonObject condition = new JsonObject();
        condition.addProperty("broadcaster_user_id", broadcaster);
        switch (type) {
            case "channel.follow" -> condition.addProperty("moderator_user_id", broadcaster);
            case "channel.chat.message" -> condition.addProperty("user_id", broadcaster);
            default -> { }
        }
        return condition;
    }

    private void subscribeAll(String forSession) {
        TwitchEventTypes types = TwitchEventTypes.getInstance();
        for (String eventType : types.getRegisteredTypes()) {
            if (!forSession.equals(sessionId)) return; // session changed meanwhile
            if (eventType.startsWith("integration.")) continue; // internal events
            if (!getConfig().isEventEnabled(types.get(eventType))) continue;
            try {
                int status = sendSubscription(eventType, forSession);
                if (status == 401) {
                    refreshTokens();
                    status = sendSubscription(eventType, forSession);
                    if (status == 401) {
                        handleError(new InvalidTokenException("Twitch rejected the token for " + eventType));
                        return;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                // One broken condition must not cancel the remaining subscriptions.
                handleError(new IllegalStateException("Subscription to " + eventType + " failed: " + e, e));
            }
        }
    }

    /** @return HTTP status; 202 means success. */
    private int sendSubscription(String type, String forSession) throws IOException, InterruptedException {
        JsonObject condition = buildCondition(type);
        if (condition == null) {
            handleError(new IllegalArgumentException("No condition for " + type
                    + ": set api param \"" + type + "\" or \"broadcaster_user_id\""));
            return 400;
        }
        JsonObject subscription = new JsonObject();
        subscription.addProperty("type", type);
        subscription.addProperty("version",
                getConfig().getApiParams(type + "#version", SUBSCRIPTION_VERSIONS.getOrDefault(type, "1")));
        subscription.add("condition", condition);

        JsonObject transport = new JsonObject();
        transport.addProperty("method", "websocket");
        transport.addProperty("session_id", forSession);
        subscription.add("transport", transport);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(eventSubUrl))
                .timeout(HTTP_TIMEOUT)
                .header("Client-ID", clientId)
                .header("Authorization", "Bearer " + accessToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(subscription.toString()))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        int status = response.statusCode();
        if (status == 401) return status; // caller refreshes the token and retries
        if (status == 409) return status; // already exists for this session: fine
        if (status != 202) {
            handleError(new IllegalStateException("Subscription to " + type + " failed: HTTP " + status + " " + response.body()));
        }
        return status;
    }

    // ---------------------------------------------------------------- WebSocket messages

    private void handleMessage(TwitchWebSocketClient client, String jsonMessage) {
        if (client.retired) return;
        lastMessageAtMillis = System.currentTimeMillis();
        JsonObject message = JsonParser.parseString(jsonMessage).getAsJsonObject();
        JsonObject metadata = message.getAsJsonObject("metadata");
        String messageType = metadata.get("message_type").getAsString();

        switch (messageType) {
            case "session_welcome" -> handleWelcome(client, message);
            case "session_keepalive" -> { }
            case "notification" -> handleNotification(metadata, message);
            case "session_reconnect" -> handleReconnect(message);
            case "revocation" -> handleRevocation(message);
            default -> LOGGER.debug("Unknown EventSub message type {}", messageType);
        }
    }

    private void handleWelcome(TwitchWebSocketClient client, JsonObject message) {
        JsonObject session = message.getAsJsonObject("payload").getAsJsonObject("session");
        String newSessionId = session.get("id").getAsString();
        JsonElement keepalive = session.get("keepalive_timeout_seconds");
        if (keepalive != null && !keepalive.isJsonNull()) keepaliveTimeoutSec = keepalive.getAsInt();

        if (client.isReconnectTarget) {
            // session_reconnect: subscriptions moved with the session, the old socket may go now.
            synchronized (socketLock) {
                if (client != reconnectClient) return;
                TwitchWebSocketClient old = activeClient;
                activeClient = client;
                reconnectClient = null;
                retire(old);
            }
            sessionId = newSessionId;
            getContext().setSessionData("session_id", newSessionId);
            return;
        }

        synchronized (socketLock) {
            if (client != activeClient) return;
            reconnectAttempts = 0;
        }
        sessionId = newSessionId;
        getContext().setSessionData("session_id", newSessionId);
        // Twitch closes the socket (4003) if nothing is subscribed within 10 s, so do it right away.
        subscribeAll(newSessionId);
    }

    private void handleReconnect(JsonObject message) {
        JsonObject session = message.getAsJsonObject("payload").getAsJsonObject("session");
        String reconnectUrl = session.get("reconnect_url").getAsString();
        synchronized (socketLock) {
            if (!isActive()) return;
            retire(reconnectClient);
            // Old socket stays open until the new one sends its welcome (Twitch docs).
            reconnectClient = new TwitchWebSocketClient(URI.create(reconnectUrl), true);
            reconnectClient.connect();
        }
    }

    private void handleRevocation(JsonObject message) {
        JsonObject subscription = message.getAsJsonObject("payload").getAsJsonObject("subscription");
        handleError(new IllegalStateException("Twitch revoked subscription " + subscription.get("type").getAsString()
                + ": " + subscription.get("status").getAsString()));
    }

    private void handleNotification(JsonObject metadata, JsonObject message) {
        JsonElement messageIdElement = metadata.get("message_id");
        String messageId = messageIdElement == null ? UUID.randomUUID().toString() : messageIdElement.getAsString();
        synchronized (seenMessageIds) {
            if (!seenMessageIds.add(messageId)) return; // duplicate (e.g. around a reconnect)
        }

        JsonObject payload = message.getAsJsonObject("payload");
        String type = payload.getAsJsonObject("subscription").get("type").getAsString();
        JsonObject event = payload.getAsJsonObject("event");

        Class<? extends TwitchEvent> eventClass = TwitchEventTypes.getInstance().get(type);
        if (eventClass == null) return; // not registered

        try {
            TwitchEvent eventInstance = eventClass
                    .getDeclaredConstructor(String.class, String.class, JsonObject.class)
                    .newInstance(messageId, getConfig().getApiName(), event);
            publishEvent(eventInstance);
        } catch (InvocationTargetException e) {
            // Unwrap: the real cause is a payload that does not match the event class.
            handleError(new IllegalStateException("Cannot parse " + type + ": " + e.getCause() + "; payload=" + event, e.getCause()));
        } catch (ReflectiveOperationException e) {
            handleError(e);
        }
    }

    private class TwitchWebSocketClient extends WebSocketClient {
        final boolean isReconnectTarget;
        volatile boolean retired;

        TwitchWebSocketClient(URI serverUri, boolean isReconnectTarget) {
            super(serverUri);
            this.isReconnectTarget = isReconnectTarget;
        }

        @Override
        public void onOpen(ServerHandshake handshake) {}

        @Override
        public void onMessage(String jsonMessage) {
            try {
                handleMessage(this, jsonMessage);
            } catch (Exception ex) {
                handleError(ex);
            }
        }

        @Override
        public void onClose(int code, String reason, boolean remote) {
            if (retired || !isActive()) return;
            boolean relevant;
            synchronized (socketLock) {
                relevant = this == activeClient || this == reconnectClient;
            }
            if (relevant) scheduleReconnect("close " + code + (reason == null || reason.isEmpty() ? "" : " " + reason));
        }

        @Override
        public void onError(Exception ex) {
            if (!retired) handleError(ex);
        }
    }
}
