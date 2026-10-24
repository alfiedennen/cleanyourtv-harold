package road.harold.upnext;

import android.os.Bundle;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;

/** Hands out a HaroldSession each time the mic button is pressed. */
public final class HaroldSessionService extends VoiceInteractionSessionService {
    @Override
    public VoiceInteractionSession onNewSession(Bundle args) {
        return new HaroldSession(this);
    }
}
