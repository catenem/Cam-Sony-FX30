package com.manualcam.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * Câmera manual (Camera2): ISO, obturador, foco, EV, balanço de branco, zoom,
 * foto JPEG e vídeo H.264/HEVC em 1080p ou 4K.
 */
public class MainActivity extends Activity {

    private static final long FRAME_30FPS_NS = 33_333_333L;
    private static final String[] WB_NAMES = {"WB Auto", "Incandescente", "Fluorescente", "Luz do dia", "Nublado", "Sombra"};
    private static final int[] WB_MODES = {
            CaptureRequest.CONTROL_AWB_MODE_AUTO,
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
            CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            CaptureRequest.CONTROL_AWB_MODE_SHADE};

    // UI
    private AutoFitTextureView textureView;
    private SeekBar sbIso, sbShutter, sbFocus, sbEv, sbZoom;
    private Spinner spWb;
    private Button btnMode, btnRes, btnCodec, btnPhoto, btnRec;
    private TextView tvInfo, tvRec;

    // Camera
    private CameraManager manager;
    private String cameraId;
    private CameraCharacteristics chars;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder builder;
    private ImageReader imageReader;
    private Surface previewSurface;
    private Size previewSize, photoSize, videoSize1080, videoSize4k;
    private int sensorOrientation = 90;
    private boolean opening = false, askedPerms = false;

    private HandlerThread bgThread;
    private Handler bg;

    // Ranges
    private int isoMin, isoMax;
    private long expMin, expMax;
    private float minFocus;
    private int evLower, evUpper;
    private float evStep = 1f;
    private float zoomMin = 1f, zoomMax = 1f;

    // Current values
    private boolean manual = true;
    private int iso = 100;
    private long exposureNs = 16_666_666L; // 1/60
    private float focus = 0f;
    private int evIndex = 0;
    private float zoom = 1f;
    private int awbMode = CaptureRequest.CONTROL_AWB_MODE_AUTO;
    private boolean videoMode = false;
    private boolean use4k = false, useHevc = true;

    // Recording
    private boolean recording = false;
    private MediaRecorder recorder;
    private ParcelFileDescriptor videoPfd;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        textureView = findViewById(R.id.texture);
        sbIso = findViewById(R.id.sbIso);
        sbShutter = findViewById(R.id.sbShutter);
        sbFocus = findViewById(R.id.sbFocus);
        sbEv = findViewById(R.id.sbEv);
        sbZoom = findViewById(R.id.sbZoom);
        spWb = findViewById(R.id.spWb);
        btnMode = findViewById(R.id.btnMode);
        btnRes = findViewById(R.id.btnRes);
        btnCodec = findViewById(R.id.btnCodec);
        btnPhoto = findViewById(R.id.btnPhoto);
        btnRec = findViewById(R.id.btnRec);
        tvInfo = findViewById(R.id.tvInfo);
        tvRec = findViewById(R.id.tvRec);

        manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            loadCharacteristics();
        } catch (Exception e) {
            toast("Não foi possível acessar a câmera: " + e.getMessage());
            finish();
            return;
        }
        setupControls();

        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { openCamera(); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                if (previewSurface != null) { previewSurface.release(); previewSurface = null; }
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
    }

    // ---------------------------------------------------------------- setup

    private void loadCharacteristics() throws CameraAccessException {
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                cameraId = id;
                chars = c;
                break;
            }
        }
        if (chars == null) throw new CameraAccessException(CameraAccessException.CAMERA_ERROR);

        Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        if (so != null) sensorOrientation = so;

        Range<Integer> isoR = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        isoMin = isoR != null ? isoR.getLower() : 50;
        isoMax = isoR != null ? Math.min(isoR.getUpper(), 6400) : 3200;
        iso = Math.max(isoMin, Math.min(iso, isoMax));

        Range<Long> expR = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        expMin = expR != null ? Math.max(expR.getLower(), 125_000L) : 125_000L;      // até 1/8000
        expMax = expR != null ? Math.min(expR.getUpper(), 250_000_000L) : 250_000_000L; // até 1/4

        Float mf = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        minFocus = mf != null ? mf : 0f;

        Range<Integer> evR = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        evLower = evR != null ? evR.getLower() : 0;
        evUpper = evR != null ? evR.getUpper() : 0;
        Rational step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        evStep = step != null ? step.floatValue() : 1f;

        Range<Float> zr = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (zr != null) { zoomMin = zr.getLower(); zoomMax = Math.min(zr.getUpper(), 10f); }
        zoom = Math.max(zoomMin, Math.min(1f, zoomMax));

        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        previewSize = pickSize(map.getOutputSizes(SurfaceTexture.class), 16, 9, 1920 * 1080);
        photoSize = pickSize(map.getOutputSizes(ImageFormat.JPEG), 4, 3, 13_000_000);
        Size[] rec = map.getOutputSizes(MediaRecorder.class);
        videoSize1080 = pickExact(rec, 1920, 1080);
        videoSize4k = pickExact(rec, 3840, 2160);
        if (videoSize1080 == null) videoSize1080 = previewSize;

        textureView.setAspectRatio(previewSize.getHeight(), previewSize.getWidth());
        imageReader = ImageReader.newInstance(photoSize.getWidth(), photoSize.getHeight(), ImageFormat.JPEG, 2);
    }

    private static Size pickSize(Size[] sizes, int rw, int rh, int maxPixels) {
        Size best = null;
        for (Size s : sizes) {
            if (s.getWidth() * rh != s.getHeight() * rw) continue;
            if (s.getWidth() * s.getHeight() > maxPixels) continue;
            if (best == null || s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight()) best = s;
        }
        return best != null ? best : sizes[0];
    }

    private static Size pickExact(Size[] sizes, int w, int h) {
        for (Size s : sizes) if (s.getWidth() == w && s.getHeight() == h) return s;
        return null;
    }

    private void setupControls() {
        sbIso.setMax(1000);
        sbShutter.setMax(1000);
        sbFocus.setMax(1000);
        sbZoom.setMax(1000);
        sbEv.setMax(Math.max(1, evUpper - evLower));

        sbIso.setProgress(logToProgress(iso, isoMin, isoMax));
        sbShutter.setProgress(logToProgress(exposureNs, expMin, expMax));
        sbFocus.setProgress(0);
        sbEv.setProgress(-evLower);
        sbZoom.setProgress(0);
        if (zoomMax <= zoomMin) sbZoom.setEnabled(false);
        if (minFocus <= 0f) sbFocus.setEnabled(false);

        bind(sbIso); bind(sbShutter); bind(sbFocus); bind(sbEv); bind(sbZoom);

        spWb.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, WB_NAMES));
        spWb.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { onControlsChanged(); }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });

        btnMode.setOnClickListener(v -> {
            manual = !manual;
            applyModeUi();
            onControlsChanged();
        });
        btnRes.setVisibility(videoSize4k != null ? View.VISIBLE : View.GONE);
        btnRes.setOnClickListener(v -> {
            use4k = !use4k;
            btnRes.setText(use4k ? "4K" : "1080p");
        });
        btnCodec.setOnClickListener(v -> {
            useHevc = !useHevc;
            btnCodec.setText(useHevc ? "HEVC" : "H.264");
        });
        btnPhoto.setOnClickListener(v -> takePhoto());
        btnRec.setOnClickListener(v -> {
            if (recording) stopRecording(true); else startRecording();
        });

        applyModeUi();
        readControls();
    }

    private void bind(SeekBar sb) {
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) { if (fromUser) onControlsChanged(); }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
    }

    private void applyModeUi() {
        btnMode.setText(manual ? "MANUAL" : "AUTO");
        setSeek(sbIso, manual);
        setSeek(sbShutter, manual);
        setSeek(sbFocus, manual && minFocus > 0f);
        setSeek(sbEv, !manual && evUpper > evLower);
    }

    private void setSeek(SeekBar sb, boolean enabled) {
        sb.setEnabled(enabled);
        sb.setAlpha(enabled ? 1f : 0.35f);
    }

    private static int logToProgress(double v, double min, double max) {
        if (max <= min) return 0;
        double f = Math.log(v / min) / Math.log(max / min);
        return (int) Math.round(Math.max(0, Math.min(1, f)) * 1000);
    }

    // -------------------------------------------------------------- controls

    private void readControls() {
        double fi = sbIso.getProgress() / 1000.0;
        iso = (int) Math.round(isoMin * Math.pow((double) isoMax / isoMin, fi));
        iso = Math.max(isoMin, Math.min(isoMax, iso));

        double fs = sbShutter.getProgress() / 1000.0;
        exposureNs = (long) (expMin * Math.pow((double) expMax / expMin, fs));

        focus = sbFocus.getProgress() / 1000f * minFocus;
        evIndex = evLower + sbEv.getProgress();
        zoom = zoomMin + sbZoom.getProgress() / 1000f * (zoomMax - zoomMin);
        awbMode = WB_MODES[Math.max(0, spWb.getSelectedItemPosition())];

        StringBuilder sbd = new StringBuilder();
        if (manual) {
            sbd.append(String.format(Locale.US, "ISO %d  ·  1/%d  ·  foco %.1f", iso,
                    Math.max(1, Math.round(1e9 / exposureNs)), focus));
        } else {
            sbd.append(String.format(Locale.US, "AUTO  ·  EV %+.1f", evIndex * evStep));
        }
        sbd.append(String.format(Locale.US, "  ·  %.1fx", zoom));
        tvInfo.setText(sbd.toString());
    }

    private void onControlsChanged() {
        readControls();
        updateRepeating();
    }

    private void applyControls(CaptureRequest.Builder b, boolean forVideo) {
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        if (manual) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
            long exp = forVideo ? Math.min(exposureNs, FRAME_30FPS_NS) : exposureNs;
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp);
            if (forVideo) b.set(CaptureRequest.SENSOR_FRAME_DURATION, FRAME_30FPS_NS);
            if (minFocus > 0f) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus);
            }
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex);
            b.set(CaptureRequest.CONTROL_AF_MODE, forVideo
                    ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        }
        b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode);
        if (zoomMax > zoomMin) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
    }

    private void updateRepeating() {
        if (session == null || builder == null) return;
        try {
            applyControls(builder, videoMode);
            session.setRepeatingRequest(builder.build(), null, bg);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            // sessão fechando; ignorar
        }
    }

    // ------------------------------------------------------------- lifecycle

    @Override
    protected void onResume() {
        super.onResume();
        startBg();
        if (!hasPermissions()) {
            if (!askedPerms) {
                askedPerms = true;
                requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 1);
            } else {
                toast("Permissões de câmera e microfone são necessárias.");
            }
            return;
        }
        if (textureView.isAvailable()) openCamera();
    }

    @Override
    protected void onPause() {
        if (recording) stopRecording(false);
        closeSession();
        if (camera != null) { camera.close(); camera = null; }
        opening = false;
        stopBg();
        super.onPause();
    }

    private boolean hasPermissions() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void startBg() {
        bgThread = new HandlerThread("camera-bg");
        bgThread.start();
        bg = new Handler(bgThread.getLooper());
        imageReader.setOnImageAvailableListener(this::onPhotoAvailable, bg);
    }

    private void stopBg() {
        if (bgThread == null) return;
        bgThread.quitSafely();
        try { bgThread.join(); } catch (InterruptedException ignored) { }
        bgThread = null;
        bg = null;
    }

    // ---------------------------------------------------------------- camera

    @SuppressLint("MissingPermission")
    private void openCamera() {
        if (camera != null || opening || !hasPermissions() || bg == null) return;
        opening = true;
        try {
            manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice c) { opening = false; camera = c; createPreviewSession(); }
                @Override public void onDisconnected(CameraDevice c) { opening = false; c.close(); camera = null; }
                @Override public void onError(CameraDevice c, int e) {
                    opening = false; c.close(); camera = null; toast("Erro na câmera: " + e);
                }
            }, bg);
        } catch (CameraAccessException | SecurityException e) {
            opening = false;
            toast("Falha ao abrir a câmera");
        }
    }

    private void closeSession() {
        if (session != null) { session.close(); session = null; }
        builder = null;
    }

    private Surface getPreviewSurface() {
        if (previewSurface == null && textureView.isAvailable()) {
            SurfaceTexture st = textureView.getSurfaceTexture();
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            previewSurface = new Surface(st);
        }
        return previewSurface;
    }

    private void createPreviewSession() {
        if (camera == null) return;
        final Surface ps = getPreviewSurface();
        if (ps == null) return;
        try {
            closeSession();
            camera.createCaptureSession(Arrays.asList(ps, imageReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                builder.addTarget(ps);
                                videoMode = false;
                                updateRepeating();
                            } catch (CameraAccessException | IllegalStateException e) {
                                toast("Falha na prévia");
                            }
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) { toast("Falha ao configurar a câmera"); }
                    }, bg);
        } catch (CameraAccessException | IllegalStateException e) {
            toast("Falha ao criar a sessão");
        }
    }

    // ----------------------------------------------------------------- photo

    private void takePhoto() {
        if (camera == null || session == null || recording) return;
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(imageReader.getSurface());
            applyControls(b, false);
            b.set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation);
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
            session.capture(b.build(), null, bg);
        } catch (CameraAccessException | IllegalStateException e) {
            toast("Falha ao tirar a foto");
        }
    }

    private void onPhotoAvailable(ImageReader reader) {
        Image img = reader.acquireLatestImage();
        if (img == null) return;
        byte[] data;
        try {
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            data = new byte[buf.remaining()];
            buf.get(data);
        } finally {
            img.close();
        }
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, "IMG_" + stamp() + ".jpg");
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ManualCam");
        Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        if (uri == null) { toast("Não foi possível salvar a foto"); return; }
        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
            os.write(data);
            toast("Foto salva em Imagens/ManualCam");
        } catch (IOException e) {
            toast("Erro ao salvar a foto");
        }
    }

    // ----------------------------------------------------------------- video

    private void startRecording() {
        if (camera == null || recording) return;
        try {
            closeSession();
            final Surface ps = getPreviewSurface();
            Size vs = (use4k && videoSize4k != null) ? videoSize4k : videoSize1080;

            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, "VID_" + stamp() + ".mp4");
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ManualCam");
            Uri uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) { toast("Não foi possível criar o arquivo"); createPreviewSession(); return; }
            videoPfd = getContentResolver().openFileDescriptor(uri, "w");

            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setOutputFile(videoPfd.getFileDescriptor());
            recorder.setVideoEncodingBitRate(vs.getWidth() >= 3840 ? 60_000_000 : 24_000_000);
            recorder.setVideoFrameRate(30);
            recorder.setVideoSize(vs.getWidth(), vs.getHeight());
            recorder.setVideoEncoder(useHevc ? MediaRecorder.VideoEncoder.HEVC : MediaRecorder.VideoEncoder.H264);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(192_000);
            recorder.setAudioSamplingRate(48_000);
            recorder.setOrientationHint(sensorOrientation);
            recorder.prepare();

            final Surface rs = recorder.getSurface();
            camera.createCaptureSession(Arrays.asList(ps, rs), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    session = s;
                    try {
                        builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        builder.addTarget(ps);
                        builder.addTarget(rs);
                        videoMode = true;
                        updateRepeating();
                        recorder.start();
                        recording = true;
                        runOnUiThread(() -> setRecordingUi(true));
                    } catch (CameraAccessException | IllegalStateException e) {
                        toast("Falha ao iniciar a gravação");
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    toast("4K/codec não suportado nesta combinação");
                    releaseRecorder();
                    createPreviewSession();
                }
            }, bg);
        } catch (Exception e) {
            toast("Erro ao preparar o vídeo: " + e.getMessage());
            releaseRecorder();
            createPreviewSession();
        }
    }

    private void stopRecording(boolean restartPreview) {
        if (!recording) return;
        recording = false;
        try { if (session != null) { session.stopRepeating(); session.abortCaptures(); } } catch (Exception ignored) { }
        try { recorder.stop(); toast("Vídeo salvo em Filmes/ManualCam"); } catch (RuntimeException e) { toast("Vídeo muito curto"); }
        releaseRecorder();
        runOnUiThread(() -> setRecordingUi(false));
        if (restartPreview) createPreviewSession();
    }

    private void releaseRecorder() {
        if (recorder != null) { try { recorder.reset(); recorder.release(); } catch (Exception ignored) { } recorder = null; }
        if (videoPfd != null) { try { videoPfd.close(); } catch (IOException ignored) { } videoPfd = null; }
    }

    private void setRecordingUi(boolean rec) {
        btnRec.setText(rec ? "■ PARAR" : "● REC");
        tvRec.setText(rec ? "● REC" : "");
        btnPhoto.setEnabled(!rec);
        btnRes.setEnabled(!rec);
        btnCodec.setEnabled(!rec);
    }

    // ----------------------------------------------------------------- utils

    private static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
    }
}
