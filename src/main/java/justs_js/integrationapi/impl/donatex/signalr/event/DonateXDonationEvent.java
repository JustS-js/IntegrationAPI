package justs_js.integrationapi.impl.donatex.signalr.event;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import justs_js.integrationapi.api.ApiEvent;

import java.math.BigDecimal;
import java.time.Instant;

public final class DonateXDonationEvent extends ApiEvent {
    private final String username;
    private final String message;
    private final BigDecimal amount;
    private final BigDecimal amountInRub;
    private final String currency;
    private final Instant createdAt;
    private final boolean test;
    private final boolean potentiallyUnsafe;

    public DonateXDonationEvent(String apiName, JsonObject rawData) {
        super(rawData.get("id").getAsString(), apiName, rawData);
        username = optionalString(rawData, "username");
        message = optionalString(rawData, "message");
        amount = rawData.get("amount").getAsBigDecimal();
        amountInRub = rawData.get("amountInRub").getAsBigDecimal();
        currency = rawData.get("currency").getAsString();
        createdAt = Instant.parse(rawData.get("timestamp").getAsString());
        test = rawData.get("isTest").getAsBoolean();
        potentiallyUnsafe = rawData.get("isPotentiallyUnsafe").getAsBoolean();
    }

    private static String optionalString(JsonObject data, String key) {
        JsonElement value = data.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    public String getId() { return getEventId(); }
    public String getUsername() { return username; }
    public String getMessage() { return message; }
    public BigDecimal getAmount() { return amount; }
    public BigDecimal getAmountInRub() { return amountInRub; }
    public String getCurrency() { return currency; }
    public Instant getCreatedAt() { return createdAt; }
    public boolean isTest() { return test; }
    public boolean isPotentiallyUnsafe() { return potentiallyUnsafe; }
}
