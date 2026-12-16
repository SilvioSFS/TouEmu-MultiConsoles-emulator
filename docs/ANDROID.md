# TouEmu para Android

O aplicativo nativo roda GBA, GB/GBC e NES em aparelhos Android 13 ou mais recentes e inclui emulação **experimental por quadros completos** de Nintendo DS e Nintendo 64. O APK universal inclui as bibliotecas nativas de `arm64-v8a`, `armeabi-v7a` e `x86_64`. As Releases também oferecem um APK para cada arquitetura. A interface usa `SurfaceView`, `AudioTrack` e o seletor de arquivos do Android. [Entrada de controles no Android](https://developer.android.com/games/sdk/game-controller/controller-input)

## Se o APK não instalar

1. Confira a versão em **Configurações → Sobre o telefone → Versão do Android**. O pacote exige Android 13 (API 33) ou mais recente. Em versões anteriores, o sistema bloqueia a instalação. [Versão mínima no Android](https://developer.android.com/guide/topics/manifest/uses-sdk-element#min)
2. Em [Releases → Assets](https://github.com/SilvioSFS/TouEmu-MultiConsoles-emulator/releases/latest), baixe **somente** o arquivo terminado em `-android-universal.apk`. Os outros três APKs são alternativas para arquiteturas específicas. O universal evita escolher uma variante incompatível. [Arquiteturas do Android](https://developer.android.com/ndk/guides/abis)
3. Abra o download concluído. Se o Android pedir autorização para a instalação, confira a origem do arquivo e a permissão do navegador ou gerenciador de arquivos que o abriu. Mantenha o Play Protect ativo.
4. Se falhar, registre o modelo, a versão do Android, o nome completo do arquivo, a mensagem exata e se era uma instalação nova ou atualização. Para conferir o download, compare o SHA-256 com o `SHA256SUMS.txt` da mesma Release.

Com o aparelho conectado para depuração, também é possível registrar o motivo da falha com o [ADB](https://developer.android.com/tools/adb#move). Para uma primeira instalação, substitua o nome do APK pelo arquivo baixado.

```bash
adb shell getprop ro.build.version.sdk
adb shell getprop ro.product.cpu.abilist
adb install TouEmu-X.Y.Z-android-universal.apk
```

## Compilar

Use um JDK 21 completo, o Android SDK e o wrapper do repositório. O app compila com a API 37.2 e tem `targetSdk` 37. Instale os componentes pelo SDK Manager do Android Studio ou pelo `sdkmanager`. [Android Gradle Plugin 9.4](https://developer.android.com/build/releases/agp-9-4-0-release-notes) · [Níveis de API no Gradle](https://developer.android.com/build#sdk)

```bash
sdkmanager 'platforms;android-37.2' 'build-tools;37.0.0' 'ndk;28.2.13676358' 'cmake;3.31.6'
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug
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

O Gradle compila os diretórios Java de `core`, `gba`, `gbc`, `nes`, `nds` e `n64` diretamente. O Maven compila os mesmos fontes no desktop. Esses módulos dependem de `java.base` e dos outros módulos compartilhados. O CMake usa o NDK no Android e o JNI do JDK no desktop. O `versionName` usa `-PtouemuVersion=X.Y.Z` no CI e a versão do POM raiz no build local padrão. O `versionCode` é calculado como `major × 1.000.000 + minor × 1.000 + patch + 1` e sobe automaticamente com o aumento da versão numérica. Os APKs da mesma versão numérica compartilham o código para distribuição direta. A Release automática calcula a versão pelos commits e tags, sem precisar alterar o POM.

Os dois builds reutilizam as revisões nativas fixadas e conferem o SHA-256. Para usar cópias locais, passe `-PmgbaArchive=/caminho/mgba-0.10.5.tar.gz` e `-PbinjnesSource=/caminho/binjnes`. As licenças dos núcleos são MPL 2.0 para mGBA e MIT para binjnes. [Fontes do mGBA](https://github.com/mgba-emu/mgba/tree/0.10.5) · [Fontes do binjnes](https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd)

## Como usar

1. Instale o APK, abra o TouEmu e toque em **Abrir ROM**. Selecione um [cartucho compatível](FORMATOS.md#cartuchos-aceitos) ou um ZIP. Arquivos `.bin` e `.rom` precisam de cabeçalho reconhecido. Se o ZIP tiver várias ROMs, escolha uma na lista. A cópia temporária fica no cache privado e é removida depois da leitura. O limite é de 128 MiB para o arquivo selecionado e de 64 MiB para a ROM descompactada de um ZIP.
2. Teste os botões na tela. Eles mudam conforme o console selecionado. Para usar um controle, pareie-o nas configurações do Android e teste o direcional, o analógico esquerdo e os botões padrão do sistema. O controle alimenta a primeira porta do console.
3. Gire o aparelho durante o jogo. Abra outro aplicativo e volte ao TouEmu para conferir a pausa e a retomada. Troque de console e confirme a imagem e o áudio.

O aplicativo oferece emulação individual. A configuração de BIOS, a biblioteca, os temas, as trapaças, a captura e o multiplayer local de DS e N64 ficam no desktop. Os dois consoles ainda carecem de estados salvos, rebobinagem e netplay em todas as plataformas.

## Nintendo DS e Nintendo 64 no celular

Após escolher uma ROM, a emulação inicia automaticamente. Cada ciclo executa o quadro completo do núcleo, entrega os botões antes da execução e coleta vídeo e áudio depois. O Android usa os mesmos [formatos de ROM e ZIP](FORMATOS.md#cartuchos-aceitos) do desktop. Não é necessário instalar um pacote de BIOS.

- **DS** usa inicialização direta. Com as telas empilhadas, toque ou arraste o dedo na tela inferior. Ao girar o aparelho e deixar a área de vídeo mais larga que alta, a tela sensível ao toque fica à direita. A tela superior e as faixas pretas ignoram o toque. Os botões virtuais incluem X e Y.
- **N64** usa inicialização HLE. Arraste o analógico à esquerda e solte para centralizar. Há direcional, A, B, L, R, Z, Start e quatro botões C. Em um controle físico compatível, o analógico esquerdo movimenta o jogador, o direito aciona os botões C e o gatilho esquerdo aciona Z.
- **Saves de bateria** ficam na pasta privada do aplicativo, em `files/saves/NDS` ou `files/saves/N64`, por hash da ROM. O app grava alterações ao pausar, trocar de jogo ou fechar a sessão e recupera o save ao abrir o mesmo cartucho. O formato segue o [save de bateria do desktop](FORMATOS.md#saves-de-ds-e-n64). No celular, só a primeira porta está ativa e não há seletor de acessórios do N64.

**Desempenho e compatibilidade são experimentais.** O DS usa seu relógio de 33,5 MHz e taxa de aproximadamente 59,83 quadros/s. O N64 usa 59,94 para cartuchos NTSC e 50 para PAL, com o resto do relógio preservado entre quadros. A emulação executa todas as instruções de cada quadro; celulares podem atrasar e exibir menos quadros por segundo, sem acelerar ou descartar a execução do jogo. A CPU e a renderização por software podem causar lentidão e falhas no áudio. Cartuchos grandes podem exceder a memória do aplicativo mesmo abaixo do limite de arquivo. Os testes anteriores usaram cartuchos sintéticos em Android 13 virtual x86-64; essa execução completa ainda precisa de validação em aparelho real. [Testes e limites](ESTADO-DO-PROJETO.md#desempenho-do-ds-e-do-n64--parcial)

### Como validar a emulação no celular

1. Com um cartucho de teste de DS que leia o toque, pressione a tela inferior e solte. Gire o aparelho, repita na tela da direita e confirme que a tela da esquerda ignora o toque.
2. Abra um cartucho de N64 que leia a porta 1, inclusive a partir de um ZIP. Mova o analógico em diagonal, solte e confira se volta ao centro. Teste A, Z e os quatro botões C.
3. Em um cartucho que use um tipo de save compatível, salve pelo próprio jogo, troque de aplicativo e volte. Reabra a mesma ROM e confira o progresso.

Se aparecer **Memória insuficiente para emular este cartucho**, tente uma ROM de teste menor. Compactar a mesma ROM não reduz a memória usada após a leitura. Se a execução parar com uma mensagem de instrução, registre a mensagem completa, o modelo do aparelho, a versão do Android, a versão do TouEmu e o formato da ROM. [Cobertura e pendências](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-8)
