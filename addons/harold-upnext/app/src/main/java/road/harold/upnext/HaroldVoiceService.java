package road.harold.upnext;

import android.service.voice.VoiceInteractionService;

/**
 * Makes Up Next the TV's default assistant, so the remote's mic button opens Harold (HaroldSession)
 * instead of Google. Selected over ADB:
 * {@code settings put secure voice_interaction_service road.harold.upnext/.HaroldVoiceService}
 * (and the same value for {@code assistant}). Everything happens in the session; this class only has to exist.
 */
public final class HaroldVoiceService extends VoiceInteractionService {
}
