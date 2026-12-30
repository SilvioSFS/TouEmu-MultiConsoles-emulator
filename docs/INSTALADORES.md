# Instaladores Linux, Windows e Android

> **TouEmu, o emulador da nostalgia**

Gere cada pacote no sistema de destino, na pasta que contém o [POM principal](../pom.xml). A versão base do POM é `1.0.0` (nas Releases automáticas do GitHub Actions, o script [.github/scripts/prepare-release.py](../.github/scripts/prepare-release.py) injeta a versão calculada via `-Dtouemu.appVersion`). O Maven precisa rodar com um JDK completo que inclua `jpackage` e `jlink` (o JDK 21 é a referência do workflow; JDK 25/27 ativa automaticamente o perfil `jpackage-jdk25-ffm` com `-Dorg.lwjgl.system.memoryBackend=ffm`). Use também Maven, CMake 3.24 ou superior e um compilador C/C++ para os núcleos nativos (`touemu_mgba`, `touemu_nes` e `touemu_vk`).

## Como o Maven chama o `jpackage` e isola nativos por plataforma

1. Em `generate-resources` (`core/`), o CMake compila apenas as bibliotecas nativas do sistema atual (`libtouemu_mgba.so`, `libtouemu_nes.so`, `libtouemu_vk.so` no Linux; `touemu_mgba.dll`, `touemu_nes.dll`, `touemu_vk.dll` com CRT estático `/MT` no Windows) e copia os textos de licença (`mGBA.txt`, `blip_buf.txt`, `inih.txt`, `binjnes.txt`).
2. Em `package` (`ui/`), os perfis automáticos `lwjgl-linux-x64`, `lwjgl-linux-arm64`, `lwjgl-windows-x64` e `lwjgl-windows-arm64` garantem que `ui/target/ui-<versão>-jar-with-dependencies.jar` contenha **somente** as bibliotecas nativas LWJGL da plataforma de destino (sem vazamento de `.dll` no Linux ou `.so` no Windows).
3. Com `-Pinstaller`, o Resources Plugin copia esse JAR e o [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md) para `ui/target/jpackage-input/` em `pre-integration-test`.
4. Em `verify`, o Exec Maven Plugin chama `jpackage` pelo JDK do Maven. Os perfis `jpackage-linux` e `jpackage-windows` selecionam o arquivo de argumentos e o ícone.
5. Os argumentos comuns definem o nome `TouEmu`, a descrição `TouEmu, o emulador da nostalgia`, a versão `${touemu.appVersion}`, a classe `org.emu.ui.Main`, a licença MIT, os módulos `java.desktop,java.management,jdk.unsupported,jdk.jfr` e as flags JVM calibradas por medição em 4 núcleos (`-Xms256m`, `-Xmx3g`, `-XX:+UseG1GC`, `-XX:MaxGCPauseMillis=10`, `-XX:ParallelGCThreads=2`, `-XX:ConcGCThreads=1`, `-XX:+TieredCompilation`, `-XX:CICompilerCount=2`, `-XX:ReservedCodeCacheSize=384m`, `-Dtouemu.jit.codeBudgetMiB=96`, `-Dtouemu.jit.compileThreshold=32`, `-XX:+HeapDumpOnOutOfMemoryError`, `-Dtouemu.dualcore.gpu=true`, `${touemu.lwjglMemoryFlag}`, mais `-Dsun.java2d.xrender=true` no Linux ou `-Dsun.java2d.d3d=true` no Windows). Os pacotes são gravados em `ui/target/installers/`.

| Plataforma | Configuração da plataforma | Saída |
| --- | --- | --- |
| Linux | [linux.args](../ui/src/main/packaging/linux.args) usa `--type deb`, nome `touemu`, revisão `1`, dependência `libvulkan1, mesa-vulkan-drivers \| vulkan-icd`, entrada no menu e ícone PNG | `ui/target/installers/touemu_1.0.0-1_amd64.deb` no Linux x64 |
| Windows | [windows.args](../ui/src/main/packaging/windows.args) usa `--type exe`, opção de diretório, grupo TouEmu no menu Iniciar, seleção de atalhos e UUID de atualização. Usa o ícone ICO | `ui/target/installers/TouEmu-1.0.0.exe` |
| Android | [android/app/build.gradle](../android/app/build.gradle) compila `core` + os 7 módulos Java + CMake NDK (`libtouemu_mgba.so`, `libtouemu_nes.so`, `libtouemu_vk.so`), `minifyEnabled true`, `shrinkResources true` e assinatura obrigatória | `android/app/build/outputs/apk/release/` (`universal`, `arm64-v8a`, `armeabi-v7a`, `x86_64`) |

[Perfis do POM de UI](../ui/pom.xml) · [Manual do jpackage para JDK 21](https://docs.oracle.com/en/java/javase/21/docs/specs/man/jpackage.html) · [Avisos de terceiros](../THIRD-PARTY-NOTICES.md).

O JAR desktop empacota todos os **7 consoles** (`gba`, `gbc`, `nes`, `nds`, `n64`, `gamecube`, `3ds`), os backends gráficos **Vulkan** e **OpenGL**, o verificador `SmokeTestRunner` (`--smoke-test`) e todos os avisos de licença (`META-INF/THIRD-PARTY-NOTICES.md` + `12/12` arquivos de licença). O workflow do GitHub Actions valida cada instalador com testes de fumaça: executa `TouEmu --smoke-test` dentro do `.deb` (Linux) e do `.exe` instalado (Windows) comprovando que GBA, GBC, NES, `touemu_vk`, LWJGL (`core`, `shaderc`, `VMA`) e a higiene de plataforma passam sem erro; no Android, valida assinatura (`apksigner`), manifesto (`aapt2 dump badging`), isolamento de ABI por APK, símbolos JNI exportados nas `.so` (`llvm-nm -D`) e preservação R8 (`dexdump`).

### Pasta externa de BIOS e chaves

A compilação e a instalação dispensam BIOS, chaves e ROMs. **Nenhum arquivo de BIOS, chave AES, ROM ou binário do LunarG Vulkan SDK entra no Git ou nos instaladores.** O desktop procura a pasta `BIOS/` na raiz da instalação (ao lado de `TouEmu.exe` no Windows; ao lado de `bin/` no Linux) ou na pasta que você escolher no **Assistente de BIOS e chaves** (**Arquivo → BIOS → Assistente de BIOS e chaves…**). [Arquivos aceitos e assistente de BIOS](BIOS.md)

## Como instalar e verificar o Vulkan (Linux Mint e Windows)

O TouEmu **não redistribui nem exige o LunarG Vulkan SDK** em tempo de execução. Ele carrega dinamicamente apenas o driver Vulkan já presente no sistema operacional (`libvulkan.so.1` no Linux/Android e `vulkan-1.dll` no Windows) e cai automaticamente para **OpenGL** se o Vulkan não estiver disponível.

### Linux Mint / Ubuntu (AMD Radeon RX 580, Intel ou NVIDIA)

1. **Instale o carregador Vulkan, o driver ICD e a ferramenta de diagnóstico:**
   - **AMD (Radeon RX 580 / Mesa RADV) e Intel:**
     ```bash
     sudo apt update
     sudo apt install libvulkan1 mesa-vulkan-drivers vulkan-tools
     ```
     *(O próprio `.deb` do TouEmu já declara `Depends: libvulkan1, mesa-vulkan-drivers | vulkan-icd`.)*
   - **NVIDIA:** instale o driver proprietário NVIDIA pelo **Gerenciador de Drivers** do Linux Mint (que inclui o ICD Vulkan) e instale `libvulkan1 vulkan-tools`.
2. **Verifique que o Vulkan está operacional:**
   ```bash
   vulkaninfo --summary
   ```
   Confirme na saída o nome da sua placa de vídeo (ex.: `AMD Radeon RX 580 2048SP (RADV POLARIS10)`), `deviceType = PHYSICAL_DEVICE_TYPE_DISCRETE_GPU` e `apiVersion >= 1.1` (no Mesa atual aparece `1.3` ou `1.4`).
3. **Verifique que o TouEmu detecta a placa via `touemu_vk`:**
   ```bash
   /opt/touemu/bin/TouEmu --smoke-test
   ```
   (ou `java -jar ui/target/ui-1.0.0-jar-with-dependencies.jar --smoke-test`). Procure a linha:
   `NativeVulkan.probe: Vulkan 1.x.x · <Sua GPU> [DISCRETE, ...]` e `SMOKE_TEST_OK`.

### Windows 10 / 11 (x64)

1. **Instale ou atualize o driver oficial da GPU** (ele já instala `C:\Windows\System32\vulkan-1.dll` e o ICD Vulkan):
   - **AMD Radeon:** [AMD Software: Adrenalin Edition](https://www.amd.com/pt/support/download/drivers.html)
   - **NVIDIA GeForce:** [Drivers NVIDIA](https://www.nvidia.com/Download/index.aspx)
   - **Intel Arc / Iris / UHD:** [Intel Graphics Driver](https://www.intel.com/content/www/us/en/download-center/home.html)
2. **Verifique que o carregador `vulkan-1.dll` está presente no sistema (PowerShell):**
   ```powershell
   Test-Path "$env:WINDIR\System32\vulkan-1.dll"
   ```
   *(Se o driver não tiver instalado o runtime ou se você quiser a ferramenta `vulkaninfo.exe`, baixe apenas o **Vulkan Runtime** oficial ou o **LunarG Vulkan SDK** em <https://vulkan.lunarg.com/sdk/home> — nunca coloque arquivos do SDK dentro do repositório do TouEmu.)*
3. **Verifique que o TouEmu detecta o Vulkan e os núcleos nativos no Windows:**
   ```powershell
   & "$env:ProgramFiles\TouEmu\TouEmu.exe" --smoke-test
   ```
   Confirme na saída `Core GBA (mGBA): OK`, `Core GBC (mGBA): OK`, `Core NES (binjnes): OK`, `Native touemu_vk (touemu_vk.dll): OK`, `NativeVulkan.probe: Vulkan 1.x.x · ...` e `SMOKE_TEST_OK`. *(A verificação em hardware Windows real permanece marcada como não verificada até teste direto no Windows.)*

## Compilar localmente — Linux Mint ou Ubuntu

Instale o CMake, compilador C/C++, Maven, um JDK completo (`openjdk-21-jdk` ou superior), `fakeroot` e `dpkg-dev`:

```bash
sudo apt install openjdk-21-jdk maven cmake build-essential fakeroot dpkg-dev
mvn -v
cmake --version
mvn -Pinstaller verify
dpkg-deb -I ui/target/installers/touemu_1.0.0-1_amd64.deb
```

Na máquina de destino, instale o `.deb` e abra **TouEmu** no menu de aplicativos:

```bash
sudo apt install ./touemu_1.0.0-1_amd64.deb
/opt/touemu/bin/TouEmu --smoke-test
```

## Compilar localmente — Windows

Instale o JDK 21, Maven, CMake e o Visual Studio Build Tools com desenvolvimento para desktop em C++. Para gerar o `.exe`, instale o **WiX Toolset 3** (`3.14.1`) e disponibilize `candle.exe` e `light.exe` no `PATH`:

```powershell
mvn -v
cmake --version
Get-Command candle.exe, light.exe
mvn -Pinstaller verify
Get-ChildItem ui/target/installers/*.exe
```

Abra o executável produzido. O assistente oferece opções de pasta, menu Iniciar e atalho na área de trabalho. A instalação interativa do `.exe` em Windows real ainda aguarda confirmação em máquina Windows.

## Compilar localmente — Android

A partir de `android/`, execute `./gradlew :app:assembleDebug` para gerar o APK universal de debug em `app/build/outputs/apk/debug/app-debug.apk`. Para distribuir, use `./gradlew :app:assembleRelease` com as variáveis `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` e `KEY_PASSWORD` configuradas (o build falha intencionalmente sem elas, aplicando `minifyEnabled true` e `shrinkResources true`). Os APKs exigem Android 13 (API 33) ou mais recente e abrangem `arm64-v8a`, `armeabi-v7a` e `x86_64`. [SDK, NDK e assinatura local](ANDROID.md) · [Secrets e permissões do GitHub Actions](GITHUB-ACTIONS.md)

## Opções da JVM dos launchers (revisão medida para 4 núcleos)

As opções configuradas em [ui/pom.xml](../ui/pom.xml) foram validadas por medição comparativa (`G1GC` vs. `ZGC Geracional`, `-Xmx2g/3g/4g` e `CICompilerCount=2` vs. automático) no **Intel Core i3-8100 (4C/4T) + Radeon RX 580** tanto em **OpenJDK 21** quanto em **OpenJDK 27** (tabela completa em [docs/DESEMPENHO.md](DESEMPENHO.md)):

- **Padrão adotado nos instaladores (4 núcleos):**
  `-Xms256m -Xmx3g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:+TieredCompilation -XX:CICompilerCount=2 -XX:ReservedCodeCacheSize=384m -Dtouemu.jit.codeBudgetMiB=96 -Dtouemu.jit.compileThreshold=32 -XX:+HeapDumpOnOutOfMemoryError -Dtouemu.dualcore.gpu=true` (mais `-Dorg.lwjgl.system.memoryBackend=ffm` no JDK 25+).
- **Por que `G1GC` + `-Xmx3g` venceu o `ZGC Geracional` no hardware de 4 núcleos:** embora o ZGC geracional zere pausas STW (`0 ms` vs. `5–9 ms` no G1), suas barreiras de carga e threads concorrentes elevaram o pico de quadro (`maxMs 21,51–22,61 ms` vs. `14,38–14,43 ms` no G1) e o consumo RSS em **`+351 a +402 MiB`** (`1.134–1.144 MiB` vs. `732–793 MiB`), além de exigir `-XX:+ZGenerational` no JDK 21 (flag removida no JDK 24+).
- **Opção manual para PCs com `≥ 8` núcleos e `≥ 16 GiB` de RAM (executando pelo JAR):**
  - **JDK 21:** `java -Xms256m -Xmx3g -XX:+UseZGC -XX:+ZGenerational -XX:ReservedCodeCacheSize=384m -jar ui/target/ui-1.0.0-jar-with-dependencies.jar`
  - **JDK 24+:** `java --enable-native-access=ALL-UNNAMED -Dorg.lwjgl.system.memoryBackend=ffm -Xms256m -Xmx3g -XX:+UseZGC -XX:ReservedCodeCacheSize=384m -jar ui/target/ui-1.0.0-jar-with-dependencies.jar`

## Diagnóstico opcional nos launchers (JFR contínuo, logs de GC e HeapDump)

- **`-XX:+HeapDumpOnOutOfMemoryError`:** já vem habilitado por padrão nos instaladores `.deb` e `.exe` (custo zero em execução normal).
- **Gravação contínua JFR (opcional, desligada por padrão):** ative em **Preferências → Desempenho → Gravação contínua JFR (diagnóstico)** ou passe `--diag-jfr` pela linha de comando (`jdk.jfr` já está incluído nos instaladores). Em caso de travamento detectado pelo Vigia, erro fatal ou ao fechar, o arquivo `.jfr` é gravado automaticamente em `~/.emulador/diagnosticos/`.
- **Logs de GC e JFR externo via JVM (opcional ao executar pelo JAR):**
  ```bash
  java -Xms256m -Xmx3g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 \
       -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath="$HOME/.emulador/diagnosticos/" \
       -Xlog:gc*:file="$HOME/.emulador/diagnosticos/gc.log":time,uptime,level,tags \
       -XX:StartFlightRecording=disk=true,maxage=5m,maxsize=64m,dumponexit=true,filename="$HOME/.emulador/diagnosticos/touemu.jfr" \
       -jar ui/target/ui-1.0.0-jar-with-dependencies.jar
  ```

## Build com código-fonte local (sem rede)

Use `-Dmgba.archive=/caminho/mgba-0.10.5.tar.gz` para o mGBA e `-Dbinjnes.source=/caminho/binjnes` para o diretório extraído da revisão fixada do binjnes. O CMake verifica o SHA-256 também com fontes locais. `mvn -o` usa o cache local de plugins e dependências Java. [Revisão fixada do binjnes](https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd)

O GitHub Actions injeta a versão `1.0.0+` calculada automaticamente a partir das tags, commits e tamanho das alterações, e publica os instaladores de Linux, Windows e Android com `SHA256SUMS.txt` quando **todos** os builds e testes de fumaça passam. [Estado do projeto](ESTADO-DO-PROJETO.md) · [GitHub Actions](GITHUB-ACTIONS.md)
