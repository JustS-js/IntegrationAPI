package justs_js.integrationapi.impl.donatex.signalr;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import justs_js.integrationapi.api.ApiConfig;
import justs_js.integrationapi.api.ApiIntegration;
import justs_js.integrationapi.api.exception.InvalidTokenException;
import justs_js.integrationapi.impl.donatex.signalr.event.DonateXDonationEvent;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Receives new donations from the public DonateX SignalR hub. */
public final class DonateXIntegrationImpl extends ApiIntegration<DonateXDonationEvent> {
    private static final HttpUrl HUB = HttpUrl.get("https://donatex.gg/api/public-donations-hub");
    private static final String SEPARATOR = "\u001e";
    private final HttpUrl hub;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .callTimeout(Duration.ofSeconds(10))
            .followRedirects(false)
            .followSslRedirects(false)
            .build();
    private volatile Thread worker;

    public DonateXIntegrationImpl(ApiConfig config) {
        this(config, HUB);
    }

    DonateXIntegrationImpl(ApiConfig config, HttpUrl hub) {
        super(config, List.of(DonateXDonationEvent.class));
        this.hub = hub;
    }

    @Override
    protected void onInit() {
        String token = getConfig().getAuthParams("accessToken");
        if (token == null || token.isBlank() || !token.chars().allMatch(c -> c > 32 && c < 127)) {
            throw new InvalidTokenException("A valid DonateX accessToken is required");
        }
    }

    @Override
    protected void connect() throws Exception {
        CompletableFuture<Void> started = new CompletableFuture<>();
        Thread thread = new Thread(() -> receive(started), "api-donatex");
        thread.setDaemon(true);
        worker = thread;
        thread.start();
        try {
            started.get(25, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw (Exception) e.getCause();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    @Override
    protected void disconnect() {
        Thread thread = worker;
        worker = null;
        if (thread != null) {
            thread.interrupt();
        }
    }

    @Override
    protected void onShutdown() {
        client.connectionPool().evictAll();
    }

    private void receive(CompletableFuture<Void> started) {
        Thread owner = Thread.currentThread();
        int retrySeconds = 1;
        while (worker == owner && isActive()) {
            Attempt attempt = new Attempt(owner);
            WebSocket socket = null;
            try {
                Request request = negotiate();
                if (worker != owner || !isActive()) {
                    return;
                }
                socket = client.newWebSocket(request, attempt);
                attempt.handshake.get(10, TimeUnit.SECONDS);
                started.complete(null);
                while (worker == owner && isActive()) {
                    try {
                        throw attempt.closed.get(15, TimeUnit.SECONDS);
                    } catch (TimeoutException e) {
                        if (System.nanoTime() - attempt.lastMessage > TimeUnit.SECONDS.toNanos(40)
                                || !socket.send("{\"type\":6}" + SEPARATOR)) {
                            throw new IOException("DonateX SignalR heartbeat timed out");
                        }
                        retrySeconds = 1;
                    }
                }
            } catch (InterruptedException e) {
                owner.interrupt();
                return;
            } catch (Exception e) {
                Exception failure = e instanceof ExecutionException && e.getCause() instanceof Exception cause
                        ? cause : e;
                if (started.completeExceptionally(failure)) {
                    return;
                }
                if (worker == owner && isActive()) {
                    handleError(failure);
                }
                if (failure instanceof InvalidTokenException) {
                    return;
                }
            } finally {
                attempt.finished = true;
                if (socket != null) {
                    socket.cancel();
                }
            }
            try {
                TimeUnit.SECONDS.sleep(retrySeconds);
                retrySeconds = Math.min(retrySeconds * 2, 30);
            } catch (InterruptedException e) {
                owner.interrupt();
                return;
            }
        }
    }

    private Request negotiate() throws IOException {
        HttpUrl url = hub.newBuilder().addPathSegment("negotiate")
                .addQueryParameter("negotiateVersion", "1").build();
        String bearer = "Bearer " + getConfig().getAuthParams("accessToken");
        Request request = new Request.Builder().url(url).header("Authorization", bearer)
                .post(RequestBody.create(new byte[0], null)).build();
        try (Response response = client.newCall(request).execute()) {
            checkStatus(response, "negotiation");
            JsonObject result = JsonParser.parseString(response.body().string()).getAsJsonObject();
            if (!result.has("connectionToken")) {
                throw new IOException("DonateX negotiation returned no connection token");
            }
            HttpUrl socketUrl = hub.newBuilder()
                    .addQueryParameter("id", result.get("connectionToken").getAsString()).build();
            return new Request.Builder().url(socketUrl).header("Authorization", bearer).build();
        }
    }

    private static void checkStatus(Response response, String stage) throws IOException {
        if (response.code() == 401 || response.code() == 403) {
            throw new InvalidTokenException("DonateX rejected the access token or its permissions");
        }
        if (!response.isSuccessful()) {
            throw new IOException("DonateX " + stage + " failed (HTTP " + response.code() + ")");
        }
    }

    private final class Attempt extends WebSocketListener {
        private final Thread owner;
        private final CompletableFuture<Void> handshake = new CompletableFuture<>();
        private final CompletableFuture<Exception> closed = new CompletableFuture<>();
        private volatile long lastMessage = System.nanoTime();
        private volatile boolean finished;

        private Attempt(Thread owner) {
            this.owner = owner;
        }

        @Override
        public void onOpen(WebSocket socket, Response response) {
            if (!socket.send("{\"protocol\":\"json\",\"version\":1}" + SEPARATOR)) {
                fail(new IOException("Could not send DonateX SignalR handshake"));
            }
        }

        @Override
        public void onMessage(WebSocket socket, String text) {
            lastMessage = System.nanoTime();
            for (String record : text.split(SEPARATOR)) {
                if (finished || worker != owner || !isActive() || closed.isDone()) {
                    return;
                }
                if (record.isEmpty()) {
                    continue;
                }
                try {
                    JsonObject message = JsonParser.parseString(record).getAsJsonObject();
                    if (!handshake.isDone()) {
                        if (message.has("error") || message.has("type")) {
                            fail(new IOException("DonateX rejected the SignalR handshake"));
                        } else {
                            handshake.complete(null);
                        }
                        continue;
                    }
                    int type = message.get("type").getAsInt();
                    if (type == 7) {
                        fail(new IOException("DonateX closed the SignalR session"));
                    } else if (type == 1 && "DonationCreated".equals(message.get("target").getAsString())
                            && isEventEnabled(DonateXDonationEvent.class)) {
                        JsonObject donation = message.getAsJsonArray("arguments").get(0).getAsJsonObject();
                        publishEvent(new DonateXDonationEvent(getConfig().getApiName(), donation));
                    }
                } catch (RuntimeException e) {
                    IOException failure = new IOException("Invalid DonateX SignalR message");
                    if (handshake.isDone()) {
                        handleError(failure);
                    } else {
                        fail(failure);
                    }
                }
            }
        }

        @Override
        public void onClosing(WebSocket socket, int code, String reason) {
            fail(new IOException("DonateX WebSocket closed (code " + code + ")"));
        }

        @Override
        public void onFailure(WebSocket socket, Throwable error, Response response) {
            try {
                if (response != null) {
                    checkStatus(response, "WebSocket upgrade");
                }
                fail(new IOException("DonateX WebSocket connection failed (" + error.getClass().getSimpleName() + ")"));
            } catch (IOException | InvalidTokenException e) {
                fail(e);
            }
        }

        private void fail(Exception error) {
            closed.complete(error);
            handshake.completeExceptionally(error);
        }
    }
}
