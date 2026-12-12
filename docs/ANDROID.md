# TouEmu para Android

O aplicativo nativo roda GBA, GB/GBC e NES em aparelhos Android 13 ou mais recentes. O APK universal inclui as bibliotecas nativas de `arm64-v8a`, `armeabi-v7a` e `x86_64`. As Releases também oferecem um APK para cada arquitetura. A interface usa `SurfaceView`, `AudioTrack` e o seletor de arquivos do Android. [Entrada de controles no Android](https://developer.android.com/games/sdk/game-controller/controller-input)

## Compilar

Use um JDK 21 completo, o Android SDK e o wrapper do repositório. O app compila com a API 37.2 e tem `targetSdk` 37. Instale os componentes pelo SDK Manager do Android Studio ou pelo `sdkmanager`. [Android Gradle Plugin 9.4](https://developer.android.com/build/releases/agp-9-4-0-release-notes) · [Níveis de API no Gradle](https://developer.android.com/build#sdk)

```bash
sdkmanager 'platforms;android-37.2' 'build-tools;37.0.0' 'ndk;28.2.13676358' 'cmake;3.31.6'
cd android
./gradlew :app:assembleDebug
```

Defina `ANDROID_HOME` ou adicione `sdk.dir` em `android/local.properties`. Em Windows, execute `gradlew.bat`. O APK universal de debug, assinado pela chave de desenvolvimento, fica em `android/app/build/outputs/apk/debug/app-debug.apk`.

## Assinar a versão de distribuição

Se já tiver uma chave de distribuição do TouEmu, use essa mesma chave nas atualizações. Para uma primeira distribuição, crie uma keystore fora do repositório com o `keytool`. O comando solicita a senha no terminal. [Assinatura de apps Android](https://developer.android.com/studio/publish/app-signing)

```bash
keytool -genkeypair -storetype JKS -keystore "$HOME/touemu-release.jks" \
  -alias touemu -keyalg RSA -keysize 3072 -validity 10000
```

Defina localmente `KEYSTORE_PATH` com o caminho absoluto, `KEY_ALIAS` com o alias escolhido e `KEYSTORE_PASSWORD` e `KEY_PASSWORD` com as senhas. Execute `./gradlew :app:assembleRelease` em `android/`. O Gradle exige a assinatura, aplica R8, reduz os recursos e grava o APK universal em `app/build/outputs/apk/release/app-release.apk`. Para gerar também os APKs separados por arquitetura, passe `-PtouemuAbiSplits=true`, como no CI. [Secrets de assinatura no GitHub](GITHUB-ACTIONS.md#configurar-o-repositório)

## Compartilhamento com o Maven

O Gradle compila os diretórios Java de `core`, `gba`, `gbc` e `nes` diretamente. O Maven compila os mesmos fontes no desktop. Esses módulos dependem de `java.base` e dos outros módulos compartilhados. O CMake usa o NDK no Android e o JNI do JDK no desktop. O `versionName` usa `-PtouemuVersion=X.Y.Z` no CI e a versão do POM raiz no build local padrão. O `versionCode` é calculado como `major × 1.000.000 + minor × 1.000 + patch + 1` e sobe automaticamente com o aumento da versão numérica. Os APKs da mesma versão numérica compartilham o código para distribuição direta. A Release automática calcula a versão pelos commits e tags, sem precisar alterar o POM.

Os dois builds reutilizam as revisões nativas fixadas e conferem o SHA-256. Para usar cópias locais, passe `-PmgbaArchive=/caminho/mgba-0.10.5.tar.gz` e `-PbinjnesSource=/caminho/binjnes`. As licenças dos núcleos são MPL 2.0 para mGBA e MIT para binjnes. [Fontes do mGBA](https://github.com/mgba-emu/mgba/tree/0.10.5) · [Fontes do binjnes](https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd)

## Como usar

1. Instale o APK, abra o TouEmu e toque em **Abrir ROM**. Selecione um cartucho próprio `.gba`, `.gb`, `.gbc`, `.nes` ou um ZIP. Se o ZIP tiver várias ROMs, escolha uma na lista. A cópia temporária fica no cache privado e é removida depois da leitura. O limite de entrada é 128 MiB.
2. Teste o direcional e os botões A, B, L, R, Start e Select na tela. Para usar um controle, pareie-o nas configurações do Android e teste o direcional, o analógico esquerdo e os botões padrão do sistema. O controle alimenta a primeira porta do console.
3. Gire o aparelho durante o jogo. Abra outro aplicativo e volte ao TouEmu para conferir a pausa e a retomada. Troque de console e confirme a imagem e o áudio.

O aplicativo usa o boot direto e oferece emulação individual. A interface desktop concentra a configuração de BIOS, os estados salvos, as trapaças, a biblioteca, os temas e o multiplayer.

A compilação, o conteúdo e a assinatura dos APKs foram verificados localmente. A execução em Android ainda requer validação em um aparelho ou emulador funcional. [Estado do projeto](ESTADO-DO-PROJETO.md#build-executado)
