package justs_js.integrationapi.impl.twitch.eventsub.event;

import com.google.gson.JsonObject;

public class TwitchChannelSubscriptionGiftEvent extends TwitchEvent {
    private final String broadcasterUserId;
    private final String broadcasterUserLogin;
    private final String broadcasterUserName;
    private final String userId;
    private final String userLogin;
    private final String userName;
    private final int total;
    private final String tier;
    private final int cumulativeTotal;
    private final boolean isAnonymous;

    public TwitchChannelSubscriptionGiftEvent(String eventId, String apiName, JsonObject rawData) {
        super(eventId, apiName, rawData);
        this.broadcasterUserId = rawData.get("broadcaster_user_id").getAsString();
        this.broadcasterUserLogin = rawData.get("broadcaster_user_login").getAsString();
        this.broadcasterUserName = rawData.get("broadcaster_user_name").getAsString();
        // Twitch sends null for anonymous gifts; substitute Twitch's own anonymous gifter account.
        this.userId = rawData.get("user_id").isJsonNull() ? "274598607" : rawData.get("user_id").getAsString();
        this.userLogin = rawData.get("user_login").isJsonNull() ? "ananonymousgifter" : rawData.get("user_login").getAsString();
        this.userName = rawData.get("user_name").isJsonNull() ? "AnAnonymousGifter" : rawData.get("user_name").getAsString();
        this.total = rawData.get("total").getAsInt();
        this.tier = rawData.get("tier").getAsString();
        this.cumulativeTotal = rawData.get("cumulative_total").isJsonNull() ? -1 : rawData.get("cumulative_total").getAsInt();
        this.isAnonymous = rawData.get("is_anonymous").getAsBoolean();
    }

    public String getBroadcasterUserId() { return broadcasterUserId; }
    public String getBroadcasterUserLogin() { return broadcasterUserLogin; }
    public String getBroadcasterUserName() { return broadcasterUserName; }
    public String getUserId() { return userId; }
    public String getUserLogin() { return userLogin; }
    public String getUserName() { return userName; }
    public int getTotal() { return total; }
    public String getTier() { return tier; }
    /**
     * -1 if anonymous or not shared by the user
     * */
    public int getCumulativeTotal() { return cumulativeTotal; }
    public boolean isAnonymous() { return isAnonymous; }
}
