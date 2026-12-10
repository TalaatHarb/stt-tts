package net.talaatharb.stttts.ui;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.inject.Inject;

import javafx.fxml.FXML;
import javafx.beans.binding.Bindings;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.TextArea;
import net.talaatharb.stttts.audio.AudioClip;
import net.talaatharb.stttts.audio.AudioPlayer;
import net.talaatharb.stttts.audio.AudioRecorder;
import net.talaatharb.stttts.service.Language;
import net.talaatharb.stttts.service.LiveSpeechToTextService;
import net.talaatharb.stttts.service.LiveSpeechToTextService.LiveSession;
import net.talaatharb.stttts.service.SpeechToTextService;
import net.talaatharb.stttts.service.Transcription;
import net.talaatharb.stttts.service.TranscriptionRequest;

/** Speech to text: record or open audio and transcribe it locally. */
public class SpeechToTextTabController {
    private final List<SpeechToTextService> services;
    private final TaskRunner runner;
    private final AudioPlayer player;
    private final AudioRecorder recorder;
    private AudioClip audio;
    private RecordingControl recording;
    private volatile LiveSession liveSession;

    @FXML private ComboBox<SpeechToTextService> engineCombo;
    @FXML private ComboBox<String> modeCombo;
    @FXML private Label modelStatus;
    @FXML private Button recordButton;
    @FXML private ProgressBar levelMeter;
    @FXML private Label audioInfo;
    @FXML private Button playButton;
    @FXML private ComboBox<Language> languageCombo;
    @FXML private CheckBox wordTimestamps;
    @FXML private Button transcribeButton;
    @FXML private TextArea transcript;
    @FXML private TextArea wordTimings;
    @FXML private Label resultInfo;

    @Inject
    public SpeechToTextTabController(List<SpeechToTextService> services, TaskRunner runner, AudioPlayer player,
            AudioRecorder recorder) {
        this.services = services;
        this.runner = runner;
        this.player = player;
        this.recorder = recorder;
    }

    @FXML
    private void initialize() {
        engineCombo.getItems().setAll(services);
        engineCombo.setCellFactory(list -> serviceCell());
        engineCombo.setButtonCell(serviceCell());
        engineCombo.valueProperty().addListener((obs, old, service) -> {
            if (service != null) {
                UiSupport.updateStatus(service, modelStatus);
                languageCombo.getItems().setAll(service.languages());
                languageCombo.getSelectionModel().selectFirst();
                if (!service.supportsWordTimestamps()) wordTimestamps.setSelected(false);
            }
        });
        engineCombo.disableProperty().bind(runner.runningProperty());
        engineCombo.getSelectionModel().selectFirst();
        modeCombo.getItems().setAll("After recording", "Live");
        modeCombo.getSelectionModel().selectFirst();
        modeCombo.disableProperty().bind(runner.runningProperty());
        languageCombo.disableProperty().bind(runner.runningProperty());
        wordTimestamps.disableProperty().bind(Bindings.createBooleanBinding(
                () -> runner.isRunning() || engineCombo.getValue() == null
                        || !engineCombo.getValue().supportsWordTimestamps(),
                runner.runningProperty(), engineCombo.valueProperty()));
        recording = new RecordingControl(recorder, recordButton, levelMeter, this::setAudio);
        recordButton.setOnAction(event -> onRecord());
        transcribeButton.disableProperty().bind(runner.runningProperty());
        setAudio(null);
    }

    private void onRecord() {
        if (recording.isActive()) {
            recording.stop();
            LiveSession live = liveSession;
            if (live != null) live.finish();
            return;
        }
        if ("After recording".equals(modeCombo.getValue())) {
            recording.toggle();
            return;
        }
        if (runner.isRunning()) {
            UiSupport.error("Busy", "Wait for the current task to finish.");
            return;
        }
        SpeechToTextService selected = engineCombo.getValue();
        if (!(selected instanceof LiveSpeechToTextService streaming)) {
            UiSupport.error("Live transcription unavailable", "Select an engine that supports live transcription.");
            return;
        }
        if (!UiSupport.confirmDownload(streaming)) return;
        Language language = languageCombo.getValue();
        TranscriptionRequest request = new TranscriptionRequest(
                language == null || Language.AUTO.equals(language) ? null : language.code(),
                wordTimestamps.isSelected());
        AtomicBoolean startFailed = new AtomicBoolean();
        recordButton.setDisable(true);
        runner.submit("Live transcription", progress -> {
            try (LiveSession live = streaming.openLive(request, progress)) {
                liveSession = live;
                TaskRunner.runLater(() -> {
                    if (progress.isCancelled()) {
                        live.finish();
                    } else if (!recording.start(live::accept)) {
                        startFailed.set(true);
                        live.finish();
                    }
                    recordButton.setDisable(false);
                });
                Transcription result = live.run(progress, partial -> TaskRunner.runLater(() -> transcript.setText(partial)));
                if (startFailed.get()) throw new java.util.concurrent.CancellationException("Microphone unavailable");
                return result;
            } finally {
                liveSession = null;
                TaskRunner.runLater(() -> {
                    if (recording.isActive()) recording.stop();
                    recordButton.setDisable(false);
                });
            }
        }, result -> show(streaming, result), error -> recordButton.setDisable(false));
    }

    private static ListCell<SpeechToTextService> serviceCell() {
        return new ListCell<>() {
            @Override
            protected void updateItem(SpeechToTextService item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.displayName());
            }
        };
    }

    private void setAudio(AudioClip clip) {
        audio = clip;
        audioInfo.setText(UiSupport.describe(clip));
        playButton.setDisable(clip == null);
    }

    @FXML
    private void onOpen() {
        UiSupport.openAudio(transcript.getScene().getWindow()).ifPresent(this::setAudio);
    }

    @FXML
    private void onPlay() {
        if (player.isPlaying()) {
            player.stop();
            return;
        }
        playButton.setText("Stop");
        UiSupport.play(player, audio, () -> playButton.setText("Play"));
    }

    @FXML
    private void onInstall() {
        UiSupport.install(runner, engineCombo.getValue(), modelStatus);
    }

    @FXML
    private void onTranscribe() {
        if (audio == null) {
            UiSupport.error("No audio", "Record something or open an audio file first.");
            return;
        }
        SpeechToTextService service = engineCombo.getValue();
        if (!UiSupport.confirmDownload(service)) {
            return;
        }
        Language language = languageCombo.getValue();
        TranscriptionRequest request = new TranscriptionRequest(
                language == null || Language.AUTO.equals(language) ? null : language.code(),
                wordTimestamps.isSelected());
        AudioClip clip = audio;
        runner.submit("Transcribing", progress -> service.transcribe(clip, request, progress),
                result -> show(service, result), null);
    }

    private void show(SpeechToTextService service, Transcription result) {
        UiSupport.updateStatus(service, modelStatus);
        transcript.setText(result.text());
        StringBuilder words = new StringBuilder();
        for (Transcription.WordTiming word : result.words()) {
            words.append(String.format("%7.2f - %7.2f  %s%n", word.start(), word.end(), word.word()));
        }
        wordTimings.setText(words.toString());
        resultInfo.setText(String.format("Language: %s, processed in %.2f s",
                result.language() == null ? "?" : result.language(), result.elapsed().toMillis() / 1000.0));
    }

    @FXML
    private void onCopy() {
        javafx.scene.input.ClipboardContent content = new javafx.scene.input.ClipboardContent();
        content.putString(transcript.getText());
        javafx.scene.input.Clipboard.getSystemClipboard().setContent(content);
    }
}
