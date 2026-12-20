# ManualCam (Java / Camera2)

Câmera manual para Android: ISO, obturador, foco, EV, balanço de branco, zoom, foto JPEG e vídeo H.264/HEVC (1080p/4K).

## Como usar
1. Instale o Android Studio (Koala ou mais novo) e abra a pasta `ManualCam`.
2. Aguarde o Gradle sincronizar (precisa de internet na 1ª vez).
3. Conecte o S23 Ultra com Depuração USB ligada e clique em Run.

Fotos ficam em Imagens/ManualCam e vídeos em Filmes/ManualCam.

## Gerar o APK pelo GitHub (sem Android Studio)
1. Crie um repositório no GitHub e envie todo o conteúdo desta pasta (inclusive `.github`).
2. Abra a aba **Actions** > **Build APK**. Se não iniciar sozinho, clique em **Run workflow**.
3. Quando terminar (uns 3-5 min), abra a execução e baixe **ManualCam-apk** em *Artifacts*.
4. Descompacte o zip baixado e instale o `app-debug.apk` no celular.
