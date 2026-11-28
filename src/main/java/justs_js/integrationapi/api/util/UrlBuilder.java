package justs_js.integrationapi.api.util;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

public class UrlBuilder {
    private final String baseUrl;
    private final Map<String, String> params;

    public UrlBuilder(String baseUrl) {
        this.baseUrl = baseUrl;
        this.params = new LinkedHashMap<>(); // stable parameter order
    }

    public UrlBuilder withParam(String key, String value) {
        params.put(key, value);
        return this;
    }

    /** application/x-www-form-urlencoded body or query string, keys and values percent-encoded. */
    public static String encodeForm(Map<String, String> params) {
        return params.entrySet().stream()
                .map(e -> encode(e.getKey()) + "=" + encode(e.getValue() == null ? "" : e.getValue()))
                .collect(Collectors.joining("&"));
    }

    public static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public String build() {
        if (params.isEmpty()) return baseUrl;
        String separator = baseUrl.contains("?") ? (baseUrl.endsWith("?") || baseUrl.endsWith("&") ? "" : "&") : "?";
        return baseUrl + separator + encodeForm(params);
    }
}
