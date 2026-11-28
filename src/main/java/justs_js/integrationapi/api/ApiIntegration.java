package justs_js.integrationapi.api;

import justs_js.integrationapi.IAPIMod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

public abstract class ApiIntegration<E extends ApiEvent> {
    protected static final Logger LOGGER = LoggerFactory.getLogger(IAPIMod.MOD_ID);

    private enum State { STOPPED, STARTING, RUNNING, STOPPING }

    private final Collection<Class<? extends E>> registeredEvents;
    private final ApiConfig config;
    private final ApiContext context;
    private final Map<Class<? extends E>, List<EventCallback<? super E>>> callbacks;
    private volatile ExecutorService callbackExecutor;

    private volatile State state = State.STOPPED;
    private final Object lifecycleLock = new Object();

    protected ApiIntegration(ApiConfig config, Collection<Class<? extends E>> registeredEvents) {
        this.config = config;
        this.registeredEvents = List.copyOf(registeredEvents);
        this.context = new ApiContext(config.getApiName(), config.getAuthParams());
        this.callbacks = new ConcurrentHashMap<>();
    }

    /** Subscribes the listener to every event type this integration knows. */
    public void subscribe(EventCallback<? super E> listener) {
        for (Class<? extends E> eventType : registeredEvents) {
            subscribe(eventType, listener);
        }
    }

    /**
     * Typed subscription: {@code subscribe(TwitchChatMessageEvent.class, e -> e.getMessageText())}
     * works without casts. Source- and binary-compatible with the 1.3 signature.
     */
    @SuppressWarnings("unchecked")
    public <T extends E> void subscribe(Class<T> eventType, EventCallback<? super T> listener) {
        callbacks.computeIfAbsent(eventType, k -> new CopyOnWriteArrayList<>())
                .add((EventCallback<? super E>) listener);
    }

    public void unsubscribe(EventCallback<? super E> listener) {
        for (Class<? extends E> eventType : registeredEvents) {
            unsubscribe(eventType, listener);
        }
    }

    public <T extends E> void unsubscribe(Class<T> eventType, EventCallback<? super T> listener) {
        List<EventCallback<? super E>> listeners = callbacks.get(eventType);
        if (listeners != null) {
            listeners.remove(listener);
        }
    }

    public final boolean start() {
        synchronized (lifecycleLock) {
            if (state != State.STOPPED) return false;

            // One thread per integration: callbacks run in the order events arrived
            // (a cached pool ran them concurrently and out of order).
            String threadName = "api-callback-" + config.getApiName();
            this.callbackExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, threadName);
                thread.setDaemon(true);
                return thread;
            });
            // STARTING already accepts events: events published from onInit()/connect()
            // (e.g. Twitch token refresh) used to be dropped because isRunning was still false.
            state = State.STARTING;
            try {
                onInit();
                connect();
                state = State.RUNNING;
                LOGGER.debug("API Integration '{}' started", config.getApiName());
                return true;
            } catch (Exception e) {
                handleError(e);
                // Roll back: release sockets and threads that were already created.
                state = State.STOPPING;
                try { disconnect(); } catch (Exception ex) { LOGGER.debug("disconnect after failed start", ex); }
                try { onShutdown(); } catch (Exception ex) { LOGGER.debug("onShutdown after failed start", ex); }
                callbackExecutor.shutdown();
                state = State.STOPPED;
                return false;
            }
        }
    }

    public final void stop() {
        synchronized (lifecycleLock) {
            if (state != State.RUNNING && state != State.STARTING) return;
            state = State.STOPPING;
            try {
                disconnect();
                onShutdown();
            } catch (Exception e) {
                handleError(e);
            } finally {
                // Always leave a consistent state, otherwise a failed disconnect() made the
                // integration impossible to stop or restart.
                state = State.STOPPED;
                callbackExecutor.shutdown();
                LOGGER.debug("API Integration '{}' stopped", config.getApiName());
            }
        }
    }

    public boolean isEventEnabled(Class<? extends E> eventType) {
        return getConfig().isEventEnabled(eventType);
    }

    /** True while the integration should keep its connection alive (also during start). */
    protected boolean isActive() {
        State s = state;
        return s == State.STARTING || s == State.RUNNING;
    }

    protected void publishEvent(E event) {
        if (!isActive()) return;

        List<EventCallback<? super E>> listeners = callbacks.get(event.getClass());
        if (listeners == null) return;
        for (EventCallback<? super E> callback : listeners) {
            invokeCallback(callback, event);
        }
    }

    private void invokeCallback(EventCallback<? super E> callback, E event) {
        ExecutorService executor = callbackExecutor;
        try {
            executor.execute(() -> {
                try {
                    callback.onEvent(event);
                } catch (Throwable e) {
                    handleError(e);
                }
            });
        } catch (RejectedExecutionException e) {
            // stop() raced with an incoming event: drop it quietly.
            LOGGER.debug("Event {} dropped: integration '{}' is stopping", event.getClass().getSimpleName(), config.getApiName());
        }
    }

    protected void handleError(Throwable error) {
        ErrorHandler handler = config.getErrorHandler();
        if (handler == null) return;
        try {
            handler.onError(error, context);
        } catch (Throwable t) {
            // A throwing user handler must not kill socket threads.
            LOGGER.error("ErrorHandler of '{}' threw", config.getApiName(), t);
        }
    }

    protected abstract void onInit() throws Exception;
    protected abstract void connect() throws Exception;
    protected abstract void disconnect() throws Exception;
    protected abstract void onShutdown() throws Exception;

    public boolean isRunning() { return state == State.RUNNING; }
    protected ApiConfig getConfig() { return config; }
    protected ApiContext getContext() { return context; }
}
