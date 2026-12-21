package com.manualcam.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Câmera manual (Camera2) com look estilo cinema aplicado em tempo real via OpenGL:
 * ISO, obturador, foco, EV, balanço de branco, zoom, foto JPEG e vídeo H.264/HEVC em 1080p ou 4K,
 * toque para focar, trava de AF/AE, grade, zebra e histograma.
 */
public class MainActivity extends Activity {

    private static final int REQ_LUT = 42;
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
    private FocusOverlayView overlay;
    private SeekBar sbIso, sbShutter, sbFocus, sbEv, sbZoom;
    private Spinner spWb;
    private Button btnMode, btnRes, btnCodec, btnPhoto, btnRec;
    private Button btnLookOn, btnLookPanel, btnGrid, btnZebra, btnHist, btnAf;
    private Button btnPreset, btnLookReset, btnSavePreset, btnDelPreset, btnLut, btnNoLut;
    private View panelControls, panelLook;
    private TextView tvInfo, tvRec;
    private SeekBar[] lookBars;
    private TextView[] lookVals;
    private boolean lookPanelOpen = false, gridOn = false, zebraOn = false, histOn = false;

    // Look / GL
    private LookSettings look;
    private volatile CubeLut lut;
    private GlPipeline gl;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // Camera
    private CameraManager manager;
    private String cameraId;
    private CameraCharacteristics chars;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder builder;
    private ImageReader imageReader;
    private Size previewSize, photoSize, videoSize1080, videoSize4k, streamSize;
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
    private int maxAfRegions = 0, maxAeRegions = 0;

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

    // Foco por toque / trava
    private MeteringRectangle[] afRegions, aeRegions;
    private volatile boolean afHold = false;      // AF no modo AUTO (mantém o foco do toque)
    private volatile boolean afScanning = false;  // aguardando o AF terminar
    private volatile boolean aeLocked = false;
    private volatile boolean afSeenScan = false;
    private volatile long afStartMs = 0;
    private int lockToken = 0;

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
        overlay = findViewById(R.id.overlay);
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
        btnLookOn = findViewById(R.id.btnLookOn);
        btnLookPanel = findViewById(R.id.btnLookPanel);
        btnGrid = findViewById(R.id.btnGrid);
        btnZebra = findViewById(R.id.btnZebra);
        btnHist = findViewById(R.id.btnHist);
        btnAf = findViewById(R.id.btnAf);
        btnPreset = findViewById(R.id.btnPreset);
        btnLookReset = findViewById(R.id.btnLookReset);
        btnSavePreset = findViewById(R.id.btnSavePreset);
        btnDelPreset = findViewById(R.id.btnDelPreset);
        btnLut = findViewById(R.id.btnLut);
        btnNoLut = findViewById(R.id.btnNoLut);
        panelControls = findViewById(R.id.panelControls);
        panelLook = findViewById(R.id.panelLook);
        tvInfo = findViewById(R.id.tvInfo);
        tvRec = findViewById(R.id.tvRec);

        look = new LookSettings(this);

        manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            loadCharacteristics();
        } catch (Exception e) {
            toast("Não foi possível acessar a câmera: " + e.getMessage());
            finish();
            return;
        }
        setupControls();
        setupLookPanel();
        setupToolbar();
        setupTouch();
        loadSavedLut();

        textureView.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, orr, ob) ->
                overlay.setPreviewSize(r - l, bt - t));

        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                if (startGl()) openCamera();
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                closeSession();
                if (camera != null) { camera.close(); camera = null; }
                stopGl();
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

        Integer mAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        Integer mAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        maxAfRegions = mAf != null ? mAf : 0;
        maxAeRegions = mAe != null ? mAe : 0;

        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        previewSize = pickSize(map.getOutputSizes(SurfaceTexture.class), 16, 9, 1920 * 1080);
        streamSize = previewSize;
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
            resetFocusState(false);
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

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------------ toolbar / look

    private void setupToolbar() {
        btnLookOn.setOnClickListener(v -> {
            look.lookOn = !look.lookOn;
            look.saveCurrent();
            pushLookToGl();
            refreshLookUi();
        });
        btnLookPanel.setOnClickListener(v -> {
            lookPanelOpen = !lookPanelOpen;
            panelControls.setVisibility(lookPanelOpen ? View.GONE : View.VISIBLE);
            panelLook.setVisibility(lookPanelOpen ? View.VISIBLE : View.GONE);
            btnLookPanel.setText(lookPanelOpen ? "VOLTAR" : "AJUSTAR LOOK");
        });
        btnGrid.setOnClickListener(v -> {
            gridOn = !gridOn;
            overlay.setGrid(gridOn);
            styleToggle(btnGrid, gridOn);
        });
        btnZebra.setOnClickListener(v -> {
            zebraOn = !zebraOn;
            if (gl != null) gl.setZebra(zebraOn);
            styleToggle(btnZebra, zebraOn);
        });
        btnHist.setOnClickListener(v -> {
            histOn = !histOn;
            if (gl != null) gl.setHistogram(histOn);
            if (!histOn) overlay.setHist(null);
            styleToggle(btnHist, histOn);
        });
        btnAf.setOnClickListener(v -> {
            resetFocusState(true);
            toast("Foco e exposição automáticos");
        });
    }

    private void styleToggle(Button b, boolean on) {
        b.setTextColor(on ? 0xFFFFD60A : 0xFFFFFFFF);
    }

    private void setupLookPanel() {
        LinearLayout container = findViewById(R.id.lookContainer);
        lookBars = new SeekBar[LookSettings.N];
        lookVals = new TextView[LookSettings.N];
        for (int i = 0; i < LookSettings.N; i++) {
            final int idx = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            TextView name = new TextView(this);
            name.setText(LookSettings.LABELS[i]);
            name.setTextColor(0xFFFFFFFF);
            name.setTextSize(12f);
            row.addView(name, new LinearLayout.LayoutParams(dp(130), ViewGroup.LayoutParams.WRAP_CONTENT));

            SeekBar sb = new SeekBar(this);
            sb.setMax(1000);
            row.addView(sb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView val = new TextView(this);
            val.setTextColor(0xFFFFD60A);
            val.setTextSize(11f);
            val.setGravity(Gravity.END);
            row.addView(val, new LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT));

            sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                    if (!fromUser) return;
                    look.v[idx] = LookSettings.fromProgress(idx, p);
                    lookVals[idx].setText(LookSettings.format(look.v[idx]));
                    pushLookToGl();
                }
                @Override public void onStartTrackingTouch(SeekBar s) { }
                @Override public void onStopTrackingTouch(SeekBar s) { look.saveCurrent(); }
            });
            lookBars[i] = sb;
            lookVals[i] = val;
            container.addView(row);
        }

        btnPreset.setOnClickListener(v -> showPresetDialog());
        btnLookReset.setOnClickListener(v -> {
            look.resetToPreset();
            refreshLookUi();
            pushLookToGl();
        });
        btnSavePreset.setOnClickListener(v -> showSaveDialog());
        btnDelPreset.setOnClickListener(v -> {
            if (look.isBuiltin(look.presetName)) {
                toast("Presets embutidos não podem ser apagados");
            } else {
                String n = look.presetName;
                look.deleteUser(n);
                refreshLookUi();
                pushLookToGl();
                toast("Preset apagado: " + n);
            }
        });
        btnLut.setOnClickListener(v -> pickLut());
        btnNoLut.setOnClickListener(v -> {
            //noinspection ResultOfMethodCallIgnored
            new File(getFilesDir(), "lut.cube").delete();
            setLut(null);
            toast("LUT removido");
        });
        refreshLookUi();
    }

    private void refreshLookUi() {
        for (int i = 0; i < LookSettings.N; i++) {
            lookBars[i].setProgress(LookSettings.toProgress(i, look.v[i]));
            lookVals[i].setText(LookSettings.format(look.v[i]));
        }
        btnPreset.setText("PRESET: " + look.presetName);
        btnLookOn.setText(look.lookOn ? "LOOK ✓" : "LOOK ✗");
        btnLut.setText(lut != null ? "LUT ✓" : "LUT...");
    }

    private void showPresetDialog() {
        final List<String> names = look.presetNames();
        new AlertDialog.Builder(this)
                .setTitle("Preset de look")
                .setItems(names.toArray(new String[0]), (d, which) -> {
                    look.applyPreset(names.get(which));
                    refreshLookUi();
                    pushLookToGl();
                })
                .show();
    }

    private void showSaveDialog() {
        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint("Nome do preset");
        new AlertDialog.Builder(this)
                .setTitle("Salvar o look atual")
                .setView(et)
                .setPositiveButton("Salvar", (d, w) -> {
                    String n = et.getText().toString().trim().replace("\n", " ");
                    if (n.isEmpty()) return;
                    if (look.isBuiltin(n)) { toast("Esse nome já é de um preset embutido"); return; }
                    look.saveUser(n);
                    refreshLookUi();
                    toast("Preset salvo: " + n);
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void pushLookToGl() {
        GlPipeline g = gl;
        if (g != null) g.setLook(look.v, look.lookOn);
    }

    // ----------------------------------------------------------------- LUT

    private void pickLut() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_LUT);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_LUT || res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        new Thread(() -> {
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                byte[] bytes = readAll(is);
                CubeLut l = CubeLut.parse(bytes);
                try (FileOutputStream fo = openFileOutput("lut.cube", MODE_PRIVATE)) { fo.write(bytes); }
                setLut(l);
                toast("LUT carregado: " + (l.title.isEmpty() ? "" : l.title + " ") + l.size + "x" + l.size + "x" + l.size);
            } catch (Exception e) {
                toast("LUT inválido: " + e.getMessage());
            }
        }).start();
    }

    private void loadSavedLut() {
        final File f = new File(getFilesDir(), "lut.cube");
        if (!f.exists()) return;
        new Thread(() -> {
            try (InputStream is = new FileInputStream(f)) {
                setLut(CubeLut.parse(readAll(is)));
            } catch (Exception ignored) { }
        }).start();
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private void setLut(CubeLut l) {
        lut = l;
        pushLutToGl();
        runOnUiThread(() -> btnLut.setText(lut != null ? "LUT ✓" : "LUT..."));
    }

    private void pushLutToGl() {
        GlPipeline g = gl;
        if (g == null) return;
        CubeLut l = lut;
        if (l == null) g.setLut(null, 0); else g.setLut(l.strip, l.size);
    }

    // -------------------------------------------------------------- GL

    private boolean startGl() {
        if (gl != null) return true;
        if (!textureView.isAvailable()) return false;
        GlPipeline g = new GlPipeline(
                bins -> overlay.setHist(bins),
                msg -> toast("Erro OpenGL: " + msg));
        if (!g.start(textureView.getSurfaceTexture(), sensorOrientation)) {
            g.stop();
            toast("Falha ao iniciar o OpenGL");
            return false;
        }
        g.setCameraBufferSize(streamSize.getWidth(), streamSize.getHeight());
        gl = g;
        g.setZebra(zebraOn);
        g.setHistogram(histOn);
        pushLookToGl();
        pushLutToGl();
        return true;
    }

    private void stopGl() {
        GlPipeline g = gl;
        gl = null;
        if (g != null) g.stop();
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
            if (aeLocked) sbd.append("  ·  AE/AF travado");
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
            if (afScanning) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
            } else if (minFocus > 0f) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus);
            }
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex);
            b.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked);
            if (afHold || afScanning) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
            } else {
                b.set(CaptureRequest.CONTROL_AF_MODE, forVideo
                        ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                        : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }
        }
        if (afRegions != null) b.set(CaptureRequest.CONTROL_AF_REGIONS, afRegions);
        if (aeRegions != null) b.set(CaptureRequest.CONTROL_AE_REGIONS, aeRegions);
        b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode);
        if (zoomMax > zoomMin) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
    }

    private synchronized void updateRepeating() {
        if (session == null || builder == null) return;
        try {
            applyControls(builder, videoMode);
            session.setRepeatingRequest(builder.build(), repeatCb, bg);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            // sessão fechando; ignorar
        }
    }

    /** Acompanha o AF após um toque: termina a busca e, no modo manual, atualiza o slider de foco. */
    private final CameraCaptureSession.CaptureCallback repeatCb = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult result) {
            if (!afScanning) return;
            long now = SystemClock.uptimeMillis();
            Integer st = result.get(CaptureResult.CONTROL_AF_STATE);
            if (st != null && st == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN) afSeenScan = true;
            boolean focused = st != null && st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED;
            boolean locked = focused || (st != null && st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED);
            boolean timeout = now - afStartMs > 3000;
            if ((locked && (afSeenScan || now - afStartMs > 600)) || timeout) {
                afScanning = false;
                final Float d = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
                if (manual && focused && d != null && minFocus > 0f) {
                    final float fd = Math.max(0f, Math.min(minFocus, d));
                    runOnUiThread(() -> {
                        sbFocus.setProgress(Math.round(fd / minFocus * 1000f));
                        onControlsChanged();
                    });
                } else {
                    updateRepeating();
                }
            }
        }
    };

    // ------------------------------------------------------- foco por toque

    private void setupTouch() {
        final GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapUp(MotionEvent e) { onPreviewTouch(e.getX(), e.getY(), false); return true; }
            @Override public void onLongPress(MotionEvent e) { onPreviewTouch(e.getX(), e.getY(), true); }
        });
        overlay.setOnTouchListener((v, e) -> gd.onTouchEvent(e));
    }

    private void onPreviewTouch(float x, float y, boolean longPress) {
        if (camera == null || session == null || gl == null) return;
        int w = textureView.getWidth(), h = textureView.getHeight();
        if (w <= 0 || h <= 0 || y > h) return;
        if (maxAfRegions <= 0) { toast("Este aparelho não suporta foco por toque"); return; }
        float u = Math.max(0f, Math.min(1f, x / w));
        float v = Math.max(0f, Math.min(1f, y / h));
        focusAt(u, v, x, y, longPress && !manual);
    }

    private void focusAt(float u, float v, float px, float py, boolean lock) {
        MeteringRectangle r = regionFor(u, v);
        afRegions = new MeteringRectangle[]{r};
        aeRegions = maxAeRegions > 0 ? new MeteringRectangle[]{r} : null;
        aeLocked = false;
        lockToken++;
        afHold = !manual;
        afScanning = true;
        afSeenScan = false;
        afStartMs = SystemClock.uptimeMillis();
        overlay.showFocus(px, py, lock);
        updateRepeating();
        triggerAf();
        readControls();
        if (lock) {
            final int token = lockToken;
            ui.postDelayed(() -> {
                if (token != lockToken) return;
                aeLocked = true;
                overlay.setLocked(true);
                updateRepeating();
                readControls();
                toast("Foco e exposição travados (toque na tela para soltar)");
            }, 900);
        }
    }

    private void triggerAf() {
        if (camera == null || session == null || gl == null) return;
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(
                    videoMode ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(gl.getCameraSurface());
            applyControls(b, videoMode);
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.capture(b.build(), repeatCb, bg);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            // sessão fechando; ignorar
        }
    }

    /** Volta ao foco/exposição automáticos contínuos, sem regiões nem travas. */
    private void resetFocusState(boolean cancelTrigger) {
        afRegions = null;
        aeRegions = null;
        afHold = false;
        afScanning = false;
        aeLocked = false;
        lockToken++;
        overlay.hideFocus();
        if (camera == null || session == null || gl == null) return;
        try {
            if (cancelTrigger) {
                CaptureRequest.Builder b = camera.createCaptureRequest(
                        videoMode ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
                b.addTarget(gl.getCameraSurface());
                applyControls(b, videoMode);
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(b.build(), null, bg);
            }
            rebuildBuilder(videoMode);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            // ignorar
        }
        readControls();
    }

    /**
     * Converte um ponto do preview (u, v em 0..1, origem no canto superior esquerdo da imagem
     * em pé) para uma região de medição nas coordenadas da matriz ativa do sensor.
     */
    private MeteringRectangle regionFor(float u, float v) {
        float nx, ny;
        switch (sensorOrientation) {
            case 90:  nx = v;        ny = 1f - u; break;
            case 180: nx = 1f - u;   ny = 1f - v; break;
            case 270: nx = 1f - v;   ny = u;      break;
            default:  nx = u;        ny = v;      break;
        }
        Rect act = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        float z = Math.max(1f, zoom);
        float cw = act.width() / z, ch = act.height() / z;
        float sa = (float) streamSize.getWidth() / streamSize.getHeight();
        if (cw / ch > sa) cw = ch * sa; else ch = cw / sa;
        float left = act.exactCenterX() - cw / 2f;
        float top = act.exactCenterY() - ch / 2f;
        float cx = left + nx * cw, cy = top + ny * ch;
        float half = Math.max(cw, ch) * 0.06f;
        int x0 = (int) Math.max(act.left, cx - half);
        int y0 = (int) Math.max(act.top, cy - half);
        int x1 = (int) Math.min(act.right - 1, cx + half);
        int y1 = (int) Math.min(act.bottom - 1, cy + half);
        return new MeteringRectangle(x0, y0, Math.max(1, x1 - x0), Math.max(1, y1 - y0),
                MeteringRectangle.METERING_WEIGHT_MAX);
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
        if (textureView.isAvailable() && startGl()) openCamera();
    }

    @Override
    protected void onPause() {
        if (recording) stopRecording(false);
        closeSession();
        if (camera != null) { camera.close(); camera = null; }
        opening = false;
        stopGl();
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
        if (camera != null || opening || !hasPermissions() || bg == null || gl == null) return;
        opening = true;
        try {
            manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice c) {
                    opening = false;
                    camera = c;
                    createSession(previewSize, false, null);
                }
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

    /** Cria o pedido repetido apontando para a superfície do GL. */
    private void rebuildBuilder(boolean video) throws CameraAccessException {
        builder = camera.createCaptureRequest(video ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
        builder.addTarget(gl.getCameraSurface());
        videoMode = video;
        updateRepeating();
    }

    /** (Re)cria a sessão com a câmera enviando quadros do tamanho {@code sz} para o OpenGL. */
    private void createSession(final Size sz, final boolean video, final Runnable onReady) {
        final GlPipeline g = gl;
        if (camera == null || g == null) return;
        streamSize = sz;
        g.setCameraBufferSize(sz.getWidth(), sz.getHeight());
        final Surface gs = g.getCameraSurface();
        try {
            closeSession();
            camera.createCaptureSession(Arrays.asList(gs, imageReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                rebuildBuilder(video);
                                if (onReady != null) onReady.run();
                            } catch (CameraAccessException | IllegalStateException e) {
                                toast("Falha na prévia");
                            }
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            toast("Falha ao configurar a câmera");
                        }
                    }, bg);
        } catch (CameraAccessException | IllegalStateException e) {
            toast("Falha ao criar a sessão");
        }
    }

    private void restorePreview() {
        if (camera == null || gl == null) return;
        try {
            if (!previewSize.equals(streamSize)) createSession(previewSize, false, null);
            else rebuildBuilder(false);
        } catch (Exception e) {
            toast("Falha ao restaurar a prévia");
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
        final byte[] data;
        try {
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            data = new byte[buf.remaining()];
            buf.get(data);
        } finally {
            img.close();
        }
        GlPipeline g = gl;
        if (g != null && look.lookOn) {
            // aplica o look na foto pelo mesmo shader do preview e do vídeo
            g.processPhoto(data, look.v.clone(), true, bmp -> {
                if (bmp == null) {
                    toast("Look não aplicado; salvando foto original");
                    saveOriginalPhoto(data);
                } else {
                    saveProcessedPhoto(bmp);
                }
            });
        } else {
            saveOriginalPhoto(data);
        }
    }

    private Uri insertPhotoUri() {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, "IMG_" + stamp() + ".jpg");
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ManualCam");
        return getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
    }

    private void saveOriginalPhoto(byte[] data) {
        Uri uri = insertPhotoUri();
        if (uri == null) { toast("Não foi possível salvar a foto"); return; }
        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
            os.write(data);
            toast("Foto salva em Imagens/ManualCam");
        } catch (IOException e) {
            toast("Erro ao salvar a foto");
        }
    }

    private void saveProcessedPhoto(final Bitmap bmp) {
        // fora da thread do GL, para não travar o preview
        new Thread(() -> {
            Uri uri = insertPhotoUri();
            if (uri == null) { toast("Não foi possível salvar a foto"); bmp.recycle(); return; }
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                bmp.compress(Bitmap.CompressFormat.JPEG, 95, os);
                toast("Foto com look salva em Imagens/ManualCam");
            } catch (IOException e) {
                toast("Erro ao salvar a foto");
            } finally {
                bmp.recycle();
            }
        }).start();
    }

    // ----------------------------------------------------------------- video

    private void startRecording() {
        if (camera == null || recording || gl == null) return;
        final GlPipeline g = gl;
        final Size vs = (use4k && videoSize4k != null) ? videoSize4k : videoSize1080;
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, "VID_" + stamp() + ".mp4");
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ManualCam");
            Uri uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) { toast("Não foi possível criar o arquivo"); return; }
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

            // o GL desenha o quadro com look na Surface do gravador
            if (!g.startEncoder(recorder.getSurface(), vs.getWidth(), vs.getHeight())) {
                throw new IllegalStateException("superfície do gravador indisponível");
            }

            final Runnable go = () -> {
                try {
                    recorder.start();
                    g.setEncoding(true);
                    recording = true;
                    runOnUiThread(() -> setRecordingUi(true));
                } catch (Exception e) {
                    toast("Falha ao iniciar a gravação: " + e.getMessage());
                    abortRecording();
                }
            };
            if (vs.equals(streamSize)) {
                rebuildBuilder(true);
                go.run();
            } else {
                createSession(vs, true, go);
            }
        } catch (Exception e) {
            toast("Erro ao preparar o vídeo: " + e.getMessage());
            abortRecording();
        }
    }

    private void abortRecording() {
        recording = false;
        GlPipeline g = gl;
        if (g != null) g.stopEncoder();
        releaseRecorder();
        runOnUiThread(() -> setRecordingUi(false));
        restorePreview();
    }

    private void stopRecording(boolean restartPreview) {
        if (!recording) return;
        recording = false;
        GlPipeline g = gl;
        if (g != null) {
            g.setEncoding(false);
            g.stopEncoder();
        }
        try { recorder.stop(); toast("Vídeo salvo em Filmes/ManualCam"); } catch (RuntimeException e) { toast("Vídeo muito curto"); }
        releaseRecorder();
        runOnUiThread(() -> setRecordingUi(false));
        if (restartPreview) restorePreview();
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
