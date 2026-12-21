package com.manualcam.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * LUT 3D no formato .cube. Os dados são reorganizados numa "faixa" 2D
 * (largura = N*N, altura = N) pronta para virar textura RGB de 8 bits:
 * o texel (x = b*N + r, y = g) guarda a cor de saída para a entrada (r, g, b).
 */
public final class CubeLut {
    public final int size;
    public final byte[] strip;
    public final String title;

    private CubeLut(int size, byte[] strip, String title) {
        this.size = size;
        this.strip = strip;
        this.title = title;
    }

    public static CubeLut parse(byte[] data) throws IOException {
        String text = new String(data, StandardCharsets.UTF_8);
        String[] lines = text.split("\n");
        int n = 0;
        String title = "";
        float[] dmin = {0f, 0f, 0f};
        float[] dmax = {1f, 1f, 1f};
        float[] rgb = null;
        int count = 0;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.charAt(0) == '#') continue;
            char c0 = line.charAt(0);
            boolean isData = (c0 >= '0' && c0 <= '9') || c0 == '-' || c0 == '+' || c0 == '.';
            if (!isData) {
                String[] t = line.split("\\s+");
                String key = t[0].toUpperCase();
                if (key.equals("TITLE")) {
                    title = line.substring(5).trim().replace("\"", "");
                } else if (key.equals("LUT_1D_SIZE")) {
                    throw new IOException("LUT 1D não é suportado (use uma LUT 3D)");
                } else if (key.equals("LUT_3D_SIZE") && t.length > 1) {
                    n = Integer.parseInt(t[1]);
                    if (n < 2 || n > 129) throw new IOException("Tamanho de LUT inválido: " + n);
                    rgb = new float[n * n * n * 3];
                } else if (key.equals("DOMAIN_MIN") && t.length > 3) {
                    for (int i = 0; i < 3; i++) dmin[i] = Float.parseFloat(t[i + 1]);
                } else if (key.equals("DOMAIN_MAX") && t.length > 3) {
                    for (int i = 0; i < 3; i++) dmax[i] = Float.parseFloat(t[i + 1]);
                }
                continue;
            }
            if (rgb == null) throw new IOException("Arquivo .cube sem LUT_3D_SIZE");
            if (count >= n * n * n) throw new IOException("Arquivo .cube com dados demais");
            String[] t = line.split("\\s+");
            if (t.length < 3) throw new IOException("Linha inválida no .cube");
            for (int i = 0; i < 3; i++) rgb[count * 3 + i] = Float.parseFloat(t[i]);
            count++;
        }
        if (rgb == null || count != n * n * n) {
            throw new IOException("Arquivo .cube incompleto (" + count + " de " + (n * n * n) + " entradas)");
        }

        byte[] strip = new byte[n * n * n * 3];
        for (int idx = 0; idx < n * n * n; idx++) {
            int r = idx % n;
            int g = (idx / n) % n;
            int b = idx / (n * n);
            int dst = (g * (n * n) + (b * n + r)) * 3;
            for (int ch = 0; ch < 3; ch++) {
                float range = dmax[ch] - dmin[ch];
                float val = range > 0f ? (rgb[idx * 3 + ch] - dmin[ch]) / range : rgb[idx * 3 + ch];
                val = Math.max(0f, Math.min(1f, val));
                strip[dst + ch] = (byte) Math.round(val * 255f);
            }
        }
        return new CubeLut(n, strip, title);
    }
}
