package justs_js.integrationapi.api;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Passed to {@link ErrorHandler}. Note: {@link #getConfig(String)} exposes auth params (tokens),
 * so error handlers must not dump the context into logs or chat.
 */
public class ApiContext {
    private final String apiName;
    private final Map<String, String> config;
    private final Map<String, Object> sessionData;

    public ApiContext(Map<String, String> config) {
        this("Anonymous API", config);
    }

    public ApiContext(String apiName, Map<String, String> config) {
        this.apiName = apiName;
        this.config = Collections.unmodifiableMap(new HashMap<>(config));
        this.sessionData = new ConcurrentHashMap<>();
    }

    public String getApiName() {
        return apiName;
    }

    public String getConfig(String key) {
        return config.get(key);
    }

    /** ConcurrentHashMap does not accept null: a null value removes the key. */
    public void setSessionData(String key, Object value) {
        if (value == null) {
            sessionData.remove(key);
        } else {
            sessionData.put(key, value);
        }
    }

    public Object getSessionData(String key) {
        return sessionData.get(key);
    }

    @Override
    public String toString() {
        return "ApiContext{apiName=" + apiName + ", sessionData=" + sessionData.keySet() + "}";
    }
}
