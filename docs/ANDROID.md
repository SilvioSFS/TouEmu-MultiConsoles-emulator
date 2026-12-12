# TouEmu para Android

O aplicativo nativo roda GBA, GB/GBC e NES em aparelhos Android 13 ou mais recentes. O APK contém as bibliotecas JNI para ARM64 (`arm64-v8a`) e x86-64 (`x86_64`). A interface usa `SurfaceView`, `AudioTrack` e o seletor de arquivos do Android. [Entrada de controles no Android](https://developer.android.com/games/sdk/game-controller/controller-input)

## Compilar

Use um JDK 21 completo, o Android SDK e o wrapper do repositório. Instale os componentes abaixo pelo SDK Manager do Android Studio ou pelo `sdkmanager`. O NDK r28 gera bibliotecas alinhadas para dispositivos com páginas de 16 KiB. [Android Gradle Plugin 8.9](https://developer.android.com/build/releases/agp-8-9-0-release-notes) · [Páginas de 16 KiB](https://developer.android.com/guide/practices/page-sizes)

```bash
sdkmanager 'platforms;android-35' 'build-tools;35.0.0' 'ndk;28.2.13676358' 'cmake;3.31.6'
cd android
./gradlew :app:assembleDebug
```

Defina `ANDROID_HOME` ou adicione `sdk.dir` em `android/local.properties`. Em Windows, execute `gradlew.bat`. O resultado de debug, assinado pela chave de desenvolvimento do SDK, fica em `android/app/build/outputs/apk/debug/app-debug.apk`.

Para gerar o APK de distribuição, defina `ANDROID_KEYSTORE_PATH` (caminho absoluto), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` e `ANDROID_KEY_PASSWORD` no ambiente, depois execute `./gradlew :app:assembleRelease`. O APK fica em `android/app/build/outputs/apk/release/app-release.apk`. Use a mesma chave para assinar versões que devem atualizar instalações existentes. [Assinatura de apps Android](https://developer.android.com/studio/publish/app-signing)

## Compartilhamento com o Maven

O Gradle compila os diretórios Java de `core`, `gba`, `gbc` e `nes` diretamente. O Maven compila os mesmos fontes no desktop. Esses módulos não importam Swing, AWT ou LWJGL. O CMake compartilhado usa o NDK no Android e o JNI do JDK no desktop. A versão do APK vem do `pom.xml` raiz. O `versionCode` deriva dos três componentes numéricos, e versões com o mesmo número base compartilham o mesmo código.

Os dois builds reutilizam as revisões nativas fixadas e conferem o SHA-256. Para usar cópias locais, passe `-PmgbaArchive=/caminho/mgba-0.10.5.tar.gz` e `-PbinjnesSource=/caminho/binjnes`. As licenças dos núcleos são MPL 2.0 para mGBA e MIT para binjnes. [Fontes do mGBA](https://github.com/mgba-emu/mgba/tree/0.10.5) · [Fontes do binjnes](https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd)

## Como usar

1. Instale o APK, abra o TouEmu e toque em **Abrir ROM**. Selecione um cartucho próprio `.gba`, `.gb`, `.gbc`, `.nes` ou um ZIP. Se o ZIP tiver várias ROMs, escolha uma na lista. A cópia temporária fica no cache privado e é removida depois da leitura. O limite de entrada é 128 MiB.
2. Teste o direcional e os botões A, B, L, R, Start e Select na tela. Para usar um controle, pareie-o nas configurações do Android e teste o direcional, o analógico esquerdo e os botões padrão do sistema. O controle alimenta a primeira porta do console.
3. Gire o aparelho durante o jogo. Abra outro aplicativo e volte ao TouEmu para conferir a pausa e a retomada. Troque de console e confirme a imagem e o áudio.

O aplicativo usa o boot direto e oferece emulação individual. A interface desktop concentra a configuração de BIOS, os estados salvos, as trapaças, a biblioteca, os temas e o multiplayer.

A compilação, o conteúdo e a assinatura dos APKs foram verificados localmente. A execução em Android ainda requer validação em um aparelho ou emulador funcional. [Estado do projeto](ESTADO-DO-PROJETO.md#build-executado)
