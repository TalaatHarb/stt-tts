package net.talaatharb.stttts.service;

import java.io.IOException;
import java.util.function.Consumer;

import net.talaatharb.stttts.model.ProgressListener;

/** An STT engine capable of displaying evolving text during microphone capture. */
public interface LiveSpeechToTextService extends SpeechToTextService {
    LiveSession openLive(TranscriptionRequest request, ProgressListener progress) throws IOException;

    interface LiveSession extends AutoCloseable {
        /** Accepts 16-bit little-endian mono PCM at the provided sample rate. */
        void accept(byte[] audio, int sampleRate);
        void finish();
        Transcription run(ProgressListener progress, Consumer<String> onPartial) throws IOException;
        @Override void close();
    }
}
