package com.manualcam.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/** Parâmetros do "look" (correção de cor), presets embutidos e presets do usuário. */
public final class LookSettings {

    public static final int N = 13;

    public static final String[] LABELS = {
            "Contraste", "Pretos (lift)", "Roll-off realces", "Saturação", "Dessat. realces",
            "Temperatura", "Tint (verde/magenta)", "Sombras (quente/frio)", "Realces (frio/quente)",
            "Tom de pele (médios)", "Intensidade LUT", "Grão", "Vinheta"};

    /** Nomes dos uniforms no shader, na mesma ordem dos parâmetros. */
    public static final String[] UNIFORMS = {
            "uContrast", "uBlacks", "uShoulder", "uSat", "uHiDesat",
            "uTemp", "uTint", "uShadowTint", "uHiTint",
            "uMidWarm", "uLutAmt", "uGrain", "uVig"};

    public static final float[] MIN = {-0.5f, 0f, 0f, 0f, 0f, -1f, -1f, -1f, -1f, -1f, 0f, 0f, 0f};
    public static final float[] MAX = {1.0f, 0.12f, 1f, 2f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f};
    public static final float[] NEUTRAL = {0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f};

    public static final String FX30 = "Estilo FX30 (aprox.)";
    public static final String NEUTRO = "Neutro (sem look)";

    private static final LinkedHashMap<String, float[]> BUILTIN = new LinkedHashMap<>();
    static {
        //                                    contr  preto  ombro  sat    hiDes  temp   tint   shTint hiTint midW   lut    grão   vig
        BUILTIN.put(FX30,                new float[]{0.30f, 0.008f, 0.55f, 0.93f, 0.25f, 0.03f, 0f, 0.20f, 0.15f, 0.30f, 1f, 0f, 0.08f});
        BUILTIN.put(NEUTRO,              NEUTRAL.clone());
        BUILTIN.put("Cinema quente",     new float[]{0.45f, 0.020f, 0.60f, 1.00f, 0.30f, 0.12f, 0f, 0.35f, 0.45f, 0.40f, 1f, 0.15f, 0.20f});
        BUILTIN.put("Cinema frio",       new float[]{0.40f, 0.020f, 0.55f, 0.90f, 0.35f, -0.12f, 0f, 0.45f, -0.20f, 0.15f, 1f, 0.12f, 0.18f});
        BUILTIN.put("P&B filme",         new float[]{0.55f, 0.020f, 0.50f, 0.00f, 0.00f, 0f, 0f, 0f, 0f, 0f, 1f, 0.35f, 0.22f});
    }

    public final float[] v = new float[N];
    public String presetName = FX30;
    public boolean lookOn = true;

    private final SharedPreferences sp;
    private final LinkedHashMap<String, float[]> user = new LinkedHashMap<>();

    public LookSettings(Context c) {
        sp = c.getSharedPreferences("look", Context.MODE_PRIVATE);
        String names = sp.getString("names", "");
        for (String n : names.split("\n")) {
            if (n.isEmpty()) continue;
            float[] a = decode(sp.getString("u_" + n, null));
            if (a != null) user.put(n, a);
        }
        lookOn = sp.getBoolean("on", true);
        float[] cur = decode(sp.getString("cur", null));
        if (cur != null) {
            System.arraycopy(cur, 0, v, 0, N);
            presetName = sp.getString("curName", FX30);
        } else {
            System.arraycopy(BUILTIN.get(FX30), 0, v, 0, N);
        }
    }

    public List<String> presetNames() {
        List<String> out = new ArrayList<>(BUILTIN.keySet());
        out.addAll(user.keySet());
        return out;
    }

    public boolean isBuiltin(String name) { return BUILTIN.containsKey(name); }

    public void applyPreset(String name) {
        float[] a = BUILTIN.containsKey(name) ? BUILTIN.get(name) : user.get(name);
        if (a == null) return;
        System.arraycopy(a, 0, v, 0, N);
        presetName = name;
        saveCurrent();
    }

    public void resetToPreset() { applyPreset(presetName); }

    public void saveUser(String name) {
        user.put(name, v.clone());
        persistUsers();
        presetName = name;
        saveCurrent();
    }

    public boolean deleteUser(String name) {
        if (user.remove(name) == null) return false;
        sp.edit().remove("u_" + name).apply();
        persistUsers();
        applyPreset(FX30);
        return true;
    }

    private void persistUsers() {
        StringBuilder names = new StringBuilder();
        SharedPreferences.Editor e = sp.edit();
        for (String n : user.keySet()) {
            names.append(n).append('\n');
            e.putString("u_" + n, encode(user.get(n)));
        }
        e.putString("names", names.toString()).apply();
    }

    public void saveCurrent() {
        sp.edit().putString("cur", encode(v)).putString("curName", presetName)
                .putBoolean("on", lookOn).apply();
    }

    // ---------------------------------------------------------------- helpers

    public static int toProgress(int i, float value) {
        float f = (value - MIN[i]) / (MAX[i] - MIN[i]);
        return Math.round(Math.max(0f, Math.min(1f, f)) * 1000f);
    }

    public static float fromProgress(int i, int progress) {
        return MIN[i] + (progress / 1000f) * (MAX[i] - MIN[i]);
    }

    public static String format(float value) {
        return String.format(Locale.US, "%.2f", value);
    }

    private static String encode(float[] a) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length; i++) {
            if (i > 0) sb.append(';');
            sb.append(a[i]);
        }
        return sb.toString();
    }

    private static float[] decode(String s) {
        if (s == null) return null;
        String[] p = s.split(";");
        if (p.length != N) return null;
        float[] a = new float[N];
        try {
            for (int i = 0; i < N; i++) a[i] = Float.parseFloat(p[i]);
        } catch (NumberFormatException e) {
            return null;
        }
        return a;
    }
}
