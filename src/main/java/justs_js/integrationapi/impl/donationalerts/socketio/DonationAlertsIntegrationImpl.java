package justs_js.integrationapi.impl.donationalerts.socketio;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.socket.client.IO;
import io.socket.client.Socket;
import justs_js.integrationapi.api.ApiConfig;
import justs_js.integrationapi.api.ApiIntegration;
import justs_js.integrationapi.api.exception.InvalidTokenException;
import justs_js.integrationapi.impl.donationalerts.socketio.event.DonationAlertsEvent;

import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;

import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.util.*;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Please consider that this api is very unstable.
 * This implementation uses {@link io.socket.client.Socket SocketIO} websocket that is designated for embedded widgets.
 * DA's widget api is not documented at all and is a subject to a constant change.
 * This implementation may (surely will) be outdated some day.
 * I'll try to keep up with DA's updates but can't guarantee anything.
 * If you want to use a properly documented implementation only for donations (without other types of notifications)
 * Consider using {@link justs_js.integrationapi.impl.donationalerts.centrifugo.DonationAlertsCentrifugoIntegrationImpl DonationAlertsCentrifugoIntegrationImpl}
 * */
public class DonationAlertsIntegrationImpl extends ApiIntegration<DonationAlertsEvent> {
    private static final String BACKUP_WSS_URL = "wss://socket.donationalerts.com:443";
    // Socket.IO closes asynchronously. Its HTTP workers must not hold the game open.
    private static final OkHttpClient HTTP_CLIENT = new OkHttpClient.Builder()
            .readTimeout(1, TimeUnit.MINUTES)
            .dispatcher(new Dispatcher(new ThreadPoolExecutor(
                    0, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
                    Thread.ofPlatform().daemon().name("DonationAlerts OkHttp Dispatcher-", 0).factory())))
            .build();

    public DonationAlertsIntegrationImpl(ApiConfig config) {
        super(config, DonationAlertsEventTypes.getInstance().getRegisteredClasses());

        this.token = config.getAuthParams("token");
        String socketUrl = config.getApiParams("wss_url");
        if (socketUrl == null) {
            socketUrl = BACKUP_WSS_URL;
        }
        this.socketUrl = socketUrl;
    }

    private final String token;
    private final String socketUrl;

    private DASocketClient webSocketClient;

    @Override
    protected void onInit() throws Exception {
        if (!isTokenValid()) {
            throw new InvalidTokenException("Token is invalid");
        }

        webSocketClient = new DASocketClient(URI.create(socketUrl));
    }

    private boolean isTokenValid() {
        return token != null && !token.isEmpty() && !token.isBlank();
    }

    @Override
    protected void connect() throws Exception {
        webSocketClient.connect();
    }

    @Override
    protected void disconnect() throws Exception {
        if (webSocketClient != null) webSocketClient.close();
    }

    @Override
    protected void onShutdown() throws Exception {
        webSocketClient = null;
    }

    private void handleSocketMessage(JsonObject message) {

        if (!message.has("alert_type") || message.get("alert_type").isJsonNull()) {
            LOGGER.debug("DA message without alert_type: {}", message);
            return;
        }
        String type = message.get("alert_type").getAsString();

        Class<? extends DonationAlertsEvent> eventClass = DonationAlertsEventTypes.getInstance().get(type);
        if (eventClass == null) {
            // This event type was not registered
            return;
        }
        if ("1".equals(type) && message.has("header")) {
            // for some reason donations duplicate if resent from panel,
            // and the "fake" notification has "header" field.
            return;
        }
        if (!getConfig().getEnabledEvents().isEmpty() && !getConfig().isEventEnabled(eventClass)) {
            return; // the config lists events and this one is not among them
        }

        try {
            DonationAlertsEvent eventInstance = eventClass
                    .getDeclaredConstructor(String.class, String.class, JsonObject.class)
                    .newInstance(UUID.randomUUID().toString(), getConfig().getApiName(), message);
            publishEvent(eventInstance);
        } catch (InvocationTargetException e) {
            handleError(new IllegalStateException("Cannot parse DA alert type " + type + ": " + e.getCause(), e.getCause()));
        } catch (ReflectiveOperationException e) {
            handleError(e);
        }
    }

    private class DASocketClient {
        private final Socket socket;

        public DASocketClient(URI serverUri) {
            IO.Options options = new IO.Options();
            options.reconnection = true;
            options.reconnectionDelayMax = 40_000;
            options.reconnectionDelay = 2_000;
            options.timeout = 30_000;
            options.callFactory = HTTP_CLIENT;
            options.webSocketFactory = HTTP_CLIENT;

            this.socket = IO.socket(serverUri, options);
            this.socket
                    // EVENT_CONNECT fires after every successful (re)connect, so "add-user" is
                    // sent exactly once per connection. The extra "reconnect" listener sent it twice.
                    .on(Socket.EVENT_CONNECT, this::onConnection)
                    .on(Socket.EVENT_CONNECT_ERROR, this::onError)
                    .on("error", this::onError)
                    .on("donation", this::onDonation);
        }

        private void onConnection(Object... objects) {
            this.socket.emit("add-user", Map.of("token", token));
        }

        private void onError(Object... objects) {
            // The payload is not always an Exception (String / JSONObject / nothing).
            Object payload = objects.length > 0 ? objects[0] : null;
            handleError(payload instanceof Throwable t ? t : new Exception("DonationAlerts socket error: " + payload));
        }

        private void onDonation(Object... objects) {
            // Exceptions must not escape into socket.io's EventThread: they bypass the ErrorHandler.
            try {
                if (objects.length == 0 || objects[0] == null) return;
                String jsonMessage = objects[0].toString(); // String or org.json.JSONObject
                handleSocketMessage(JsonParser.parseString(jsonMessage).getAsJsonObject());
            } catch (Exception e) {
                handleError(e);
            }
        }

        public void connect() {
            this.socket.connect();
        }

        public void close() {
            this.socket.close();
        }
    }
}
