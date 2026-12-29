# Instaladores Linux, Windows e Android

Gere cada pacote no sistema de destino, na pasta que contém o [POM principal](../pom.xml). A versão atual do POM é `0.1.0`. O Maven precisa rodar com um JDK completo que inclua `jpackage` e `jlink`. O JDK 21 é a referência do workflow. Use também Maven, CMake 3.24 ou superior e um compilador C/C++ para as bibliotecas nativas do mGBA e binjnes.

## Como o Maven chama o jpackage

1. Em `package`, o Assembly Plugin cria `ui/target/ui-<versão>-jar-with-dependencies.jar`.
2. Com `-Pinstaller`, o Resources Plugin copia esse JAR para `ui/target/jpackage-input/` em `pre-integration-test`.
3. Em `verify`, o Exec Maven Plugin chama `jpackage` pelo JDK do Maven. Os perfis `jpackage-linux` e `jpackage-windows` são ativados pelo sistema operacional e selecionam o arquivo de argumentos e o ícone.
4. Os argumentos comuns definem o nome `TouEmu`, a descrição `TouEmu, o emulador da nostalgia`, a versão de `touemu.appVersion` (padrão do POM), a classe `org.emu.ui.Main`, a licença MIT, os módulos `java.desktop,java.management,jdk.unsupported,jdk.jfr` e as flags JVM calibradas (`-Xms256m`, `-Xmx3g`, `-XX:+UseG1GC`, `-XX:MaxGCPauseMillis=10`, `-XX:ParallelGCThreads=2`, `-XX:ConcGCThreads=1`, `-XX:+TieredCompilation`, `-XX:+HeapDumpOnOutOfMemoryError`, `-Dtouemu.dualcore.gpu=true`, mais `-Dsun.java2d.xrender=true` no Linux ou `-Dsun.java2d.d3d=true` no Windows). Os pacotes são escritos em `ui/target/installers/`.

| Plataforma | Configuração da plataforma | Saída |
| --- | --- | --- |
| Linux | [linux.args](../ui/src/main/packaging/linux.args) usa `--type deb`, nome `touemu`, revisão `1`, entrada no menu e ícone PNG | `ui/target/installers/touemu_0.1.0-1_amd64.deb` no Linux x64 |
| Windows | [windows.args](../ui/src/main/packaging/windows.args) usa `--type exe`, opção de diretório, grupo TouEmu no menu Iniciar, seleção de atalhos e UUID de atualização. Usa o ícone ICO | `ui/target/installers/*.exe` |

[Perfis do POM de UI](../ui/pom.xml) · [Manual do jpackage para JDK 21](https://docs.oracle.com/en/java/javase/21/docs/specs/man/jpackage.html).

O JAR usado nos dois sistemas inclui os módulos experimentais `nds` e `n64` e os temas do desktop. O workflow confere a presença de `NdsConsole.class` e `N64Console.class` em `jpackage-input`. No Android, o Gradle compila os mesmos núcleos Java no APK universal e nas variantes por arquitetura. [Validação dos pacotes com DS e N64](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-7)

### Pasta externa de BIOS do DS e N64

A compilação e a instalação dispensam as BIOS. O JAR e os instaladores não incluem a pasta `BIOS/`. O desktop procura essa pasta na raiz da instalação, mesmo ao abrir o TouEmu por um atalho. No Windows ela fica ao lado de `TouEmu.exe`. No Linux fica ao lado do diretório `bin/`. Para usar uma pasta já existente sem escrever no diretório de instalação, selecione-a em **Arquivo → BIOS** para cada console. [Arquivos aceitos e execução pelo JAR](BIOS.md#firmware-experimental-de-nintendo-ds-e-nintendo-64)

## Linux Mint ou Ubuntu

Instale o CMake e o compilador, o Maven e um JDK completo. Para o `.deb`, instale também `fakeroot` e `dpkg-dev`.

```bash
sudo apt install openjdk-21-jdk maven cmake build-essential fakeroot dpkg-dev
mvn -v
cmake --version
mvn -Pinstaller clean verify
dpkg-deb -I ui/target/installers/touemu_0.1.0-1_amd64.deb
```

Na máquina de destino, use o nome do pacote baixado. Abra **TouEmu** no menu de aplicativos após instalar.

```bash
sudo apt install ./touemu_0.1.0-1_amd64.deb
```

## Windows

Instale o JDK 21, Maven, CMake e o Visual Studio Build Tools com desenvolvimento para desktop em C++. Para reproduzir o workflow, instale o **WiX Toolset 3** e disponibilize `candle.exe` e `light.exe` no `PATH`. Use um terminal PowerShell com acesso a essas ferramentas.

```powershell
mvn -v
cmake --version
Get-Command candle.exe, light.exe
mvn -Pinstaller clean verify
Get-ChildItem ui/target/installers/*.exe
```

Abra o executável produzido. O assistente está configurado para oferecer as opções de pasta, menu Iniciar e atalho na área de trabalho. A geração e a instalação do `.exe` ainda precisam de verificação em Windows.

## Android

A partir de `android/`, execute `./gradlew :app:assembleDebug` para gerar o APK universal de debug em `app/build/outputs/apk/debug/app-debug.apk`. Para distribuir, use `./gradlew :app:assembleRelease` com as variáveis de assinatura configuradas. Por padrão, os APKs usam a versão do POM. Exigem Android 13 ou mais recente e abrangem ARM64, ARM de 32 bits e x86-64. [SDK, NDK e assinatura local](ANDROID.md) · [Secrets e permissões do GitHub Actions](GITHUB-ACTIONS.md)

Para testar em um aparelho ou emulador conectado, execute `adb install app/build/outputs/apk/debug/app-debug.apk` e abra **TouEmu**. Pelo próprio Android, também é possível abrir o arquivo APK e autorizar a instalação para o aplicativo que o abriu. [Executar em um dispositivo](https://developer.android.com/studio/run/device)

## Diagnóstico opcional nos launchers (JFR contínuo, logs de GC e HeapDump)

- **`-XX:+HeapDumpOnOutOfMemoryError`:** já vem habilitado por padrão nos instaladores `.deb` e `.exe` (custo zero em execução normal).
- **Gravação contínua JFR (opcional, desligada por padrão):** ative em **Preferências → Desempenho → Gravação contínua JFR (diagnóstico)** ou passe `--diag-jfr` pela linha de comando (o módulo `jdk.jfr` já vai incluído no runtime dos instaladores). Em caso de travamento detectado pelo Vigia, erro fatal ou ao fechar, o arquivo `.jfr` é gravado automaticamente em `~/.emulador/diagnosticos/`.
- **Logs de GC e JFR externo via JVM (opcional ao executar pelo JAR):**
  ```bash
  java -Xms256m -Xmx3g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 \
       -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath="$HOME/.emulador/diagnosticos/" \
       -Xlog:gc*:file="$HOME/.emulador/diagnosticos/gc.log":time,uptime,level,tags \
       -XX:StartFlightRecording=disk=true,maxage=5m,maxsize=64m,dumponexit=true,filename="$HOME/.emulador/diagnosticos/touemu.jfr" \
       -jar ui/target/ui-0.1.0-jar-with-dependencies.jar
  ```

## Build com código-fonte local

Use `-Dmgba.archive=/caminho/mgba-0.10.5.tar.gz` para o mGBA e `-Dbinjnes.source=/caminho/binjnes` para o diretório extraído da revisão fixada do binjnes. O CMake verifica o SHA-256 também com fontes locais. `mvn -o` usa o cache de plugins e dependências Java. Para compilar sem rede, indique os dois caminhos e tenha os plugins e dependências Java no cache. [Revisão fixada do binjnes](https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd)

A confirmação dos pacotes e os testes pendentes estão no estado do projeto. O GitHub Actions injeta a versão calculada a partir das tags e dos commits. Publica os instaladores de Linux, Windows e Android em uma nova Release quando um push elegível em `main` conclui todos os builds. [Estado do projeto](ESTADO-DO-PROJETO.md) · [GitHub Actions](GITHUB-ACTIONS.md)
