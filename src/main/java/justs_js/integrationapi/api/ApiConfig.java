package justs_js.integrationapi.api;

import justs_js.integrationapi.IAPIMod;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

public class ApiConfig {
    private final String apiName;
    private final Map<String, String> authParams;
    private final Map<String, String> apiParams;
    private final Set<Class<? extends ApiEvent>> enabledEvents;
    private final ErrorHandler errorHandler;
    private static final Logger LOGGER = LoggerFactory.getLogger(IAPIMod.MOD_ID);

    /** Default handler: logs the full stack trace, not only the message. */
    public static final ErrorHandler LOGGING_ERROR_HANDLER =
            (error, context) -> LOGGER.error("[{}] {}", context.getApiName(), error.toString(), error);

    private ApiConfig(Builder builder) {
        this.apiName = builder.apiName;
        // Copies, not views: reusing the Builder after build() must not change this config.
        this.authParams = Collections.unmodifiableMap(new HashMap<>(builder.authParams));
        this.apiParams = Collections.unmodifiableMap(new HashMap<>(builder.apiParams));
        this.enabledEvents = Collections.unmodifiableSet(new LinkedHashSet<>(builder.enabledEvents));
        this.errorHandler = builder.errorHandler;
    }

    public static class Builder {
        private String apiName = "Anonymous API";
        private final Map<String, String> authParams = new HashMap<>();
        private final Map<String, String> apiParams = new HashMap<>();
        private final Set<Class<? extends ApiEvent>> enabledEvents = new LinkedHashSet<>();
        private ErrorHandler errorHandler = LOGGING_ERROR_HANDLER;

        public Builder withApiName(@NotNull String apiName) {
            this.apiName = Objects.requireNonNull(apiName, "apiName");
            return this;
        }

        public Builder withAuthParam(String key, String value) {
            this.authParams.put(key, value);
            return this;
        }

        public Builder withApiParam(String key, String value) {
            this.apiParams.put(key, value);
            return this;
        }

        public Builder enableEvent(Class<? extends ApiEvent> eventType) {
            this.enabledEvents.add(Objects.requireNonNull(eventType, "eventType"));
            return this;
        }

        public Builder withErrorHandler(@NotNull ErrorHandler errorHandler) {
            this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
            return this;
        }

        public ApiConfig build() {
            return new ApiConfig(this);
        }
    }

    public String getApiName() {
        return apiName;
    }

    public Map<String, String> getAuthParams() {
        return authParams;
    }

    public String getAuthParams(String key) {
        return authParams.get(key);
    }

    public Map<String, String> getApiParams() {
        return apiParams;
    }

    public String getApiParams(String key) {
        return apiParams.get(key);
    }

    public String getApiParams(String key, String fallback) {
        String value = apiParams.get(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    public boolean isEventEnabled(Class<? extends ApiEvent> eventType) {
        return enabledEvents.contains(eventType);
    }

    /** Kept as List for binary compatibility with 1.3. */
    public List<Class<? extends ApiEvent>> getEnabledEvents() {
        return List.copyOf(enabledEvents);
    }

    public ErrorHandler getErrorHandler() {
        return errorHandler;
    }

    @Override
    public String toString() {
        // Never print secrets: only key names of authParams.
        return "ApiConfig{apiName=" + apiName + ", authParams=" + authParams.keySet()
                + ", apiParams=" + apiParams + ", enabledEvents=" + enabledEvents + "}";
    }
}
