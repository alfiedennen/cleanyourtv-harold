package road.harold.upnext;

import android.content.Intent;
import android.os.RemoteException;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;

/**
 * Android won't accept a voice interaction service without a recognition service of its own. Harold's
 * speech-to-text happens in Home Assistant, not here, so this one just declines; apps' own mic buttons keep
 * using the system recogniser (voice_recognition_service), which we leave set to Google's.
 */
public final class HaroldRecognitionService extends RecognitionService {
    @Override
    protected void onStartListening(Intent intent, Callback listener) {
        try {
            listener.error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY);
        } catch (RemoteException ignored) {
        }
    }

    @Override
    protected void onCancel(Callback listener) {
    }

    @Override
    protected void onStopListening(Callback listener) {
    }
}
