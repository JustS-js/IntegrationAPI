package justs_js.integrationapi.impl.donationalerts.centrifugo;

import justs_js.integrationapi.api.EventTypes;
import justs_js.integrationapi.impl.donationalerts.centrifugo.event.*;

public class DonationAlertsCentrifugoEventTypes extends EventTypes<DonationAlertsCentrifugoEvent> {
    public final Class<? extends DonationAlertsCentrifugoEvent> DONATION = register("donation", DonationAlertsDonationEvent.class);
    public final Class<? extends DonationAlertsCentrifugoEvent> GOAL = register("goal", DonationAlertsGoalEvent.class);
    public final Class<? extends DonationAlertsCentrifugoEvent> POLL = register("poll", DonationAlertsPollEvent.class);

    // Eager init: the lazy version was not thread-safe and could create two registries.
    private static final DonationAlertsCentrifugoEventTypes INSTANCE = new DonationAlertsCentrifugoEventTypes();
    public static DonationAlertsCentrifugoEventTypes getInstance() {
        return INSTANCE;
    }
}
