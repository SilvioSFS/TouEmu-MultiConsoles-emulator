# TouEmu

TouEmu é um emulador em Java para Linux, Windows e Android. A interface desktop em Swing usa um tema retrô e oferece uma moldura para cada console. As duas interfaces aceitam cartuchos soltos ou em ZIP. GBA e GB/GBC usam o núcleo nativo mGBA, e NES usa o binjnes.

## Baixar e instalar

**[Baixar instaladores em Releases](https://github.com/SilvioSFS/TouEmu-MultiConsoles-emulator/releases)** · [Última versão estável](https://github.com/SilvioSFS/TouEmu-MultiConsoles-emulator/releases/latest)

Em **Assets** da versão publicada, escolha o arquivo do seu sistema.

Para lançar uma versão, faça **Commit to main** e **Push origin** pelo GitHub Desktop. O Actions usa os commits desde a última tag para calcular a versão, criar a próxima tag e publicar os instaladores. Use `feat:` para minor, `fix:`, `perf:` ou `refactor:` para patch e `!` ou `BREAKING CHANGE:` para major. Para pular a publicação do push, inclua `[skip release]` na mensagem do último commit. [Fluxo de publicação e solução de falhas](docs/GITHUB-ACTIONS.md) [Instaladores no GitHub Actions](https://github.com/SilvioSFS/TouEmu-MultiConsoles-emulator/actions/workflows/release.yml)

| Sistema | Instalador |
| --- | --- |
| Linux Mint e Ubuntu | `.deb` |
| Windows | `.exe` |
| Android 13 ou mais recente | **`TouEmu-X.Y.Z-android-universal.apk`** (recomendado) |

O runtime Java vem incluído nos instaladores desktop.

**Linux Mint e Ubuntu.** Na pasta do download, instale o `.deb` com o nome do arquivo baixado. Abra **TouEmu** pelo menu de aplicativos.

```bash
sudo apt install ./TouEmu-0.1.0-linux-amd64.deb
```

**Windows.** Execute o `.exe` baixado. O assistente está configurado para oferecer a escolha da pasta de instalação e dos atalhos. Abra **TouEmu** pelo menu Iniciar ou pelo atalho na área de trabalho, se criado.

**Android.** Baixe apenas o arquivo terminado em `-android-universal.apk` em **Assets**. Ele inclui ARM64, ARMv7 e x86-64. Instale, abra o TouEmu e toque em **Abrir ROM**. O aplicativo oferece controles na tela e aceita gamepads mapeados pelo Android. [Ajuda se o APK não instalar](docs/ANDROID.md#se-o-apk-não-instalar)

## Consoles

| Console | Cartuchos aceitos, inclusive dentro de ZIP | Estado atual |
| --- | --- | --- |
| Game Boy Advance | `.gba` | Executa com BIOS ou inicialização direta |
| Game Boy / Game Boy Color | `.gb`, `.gbc` | Executa com boot ROM ou inicialização direta |
| NES | `.nes` com cabeçalho iNES ou NES 2.0 | Executa cartuchos aceitos pelo binjnes. A cobertura de mapeadores ainda é parcial |
| Nintendo DS | `.nds` | Prévia experimental com duas telas e toque por mouse no desktop ou pelo dedo no Android |
| Nintendo 64 | `.z64`, `.n64`, `.v64` | Prévia experimental com analógico e botões C e Z, inclusive virtuais no Android |

As prévias de DS e N64 entram na biblioteca do desktop e foram testadas com cartuchos sintéticos. A compatibilidade com jogos comerciais e o desempenho em celulares ainda precisam de validação. [Controles e limites no Android](docs/ANDROID.md#nintendo-ds-e-nintendo-64-no-celular)

![Tela inicial do TouEmu com o logo e os consoles disponíveis](docs/tela-inicial.png)

**Os instaladores e o JAR são gerados sem ROMs de jogos e sem arquivos de BIOS.** Use seus próprios cartuchos e BIOS. O histórico deste checkout ainda contém arquivos de BIOS rastreados pelo Git. Consulte o [estado do projeto](docs/ESTADO-DO-PROJETO.md) antes de preparar uma publicação.

## Compilar e executar

Na pasta que contém o POM principal, use um JDK completo, Maven, CMake 3.24 ou superior e um compilador C/C++. O projeto compila para Java 17 e o workflow usa o JDK 21. No Linux, `build-essential` fornece o compilador e as ferramentas de build. No Windows, use o Visual Studio Build Tools com a carga de trabalho de desenvolvimento para desktop em C++. [POM principal](pom.xml)

```bash
mvn clean verify
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar
```

O build compila o mGBA 0.10.5 e o binjnes para o sistema e a arquitetura da máquina e verifica o SHA-256 dos fontes. Para usar cópias locais, passe `-Dmgba.archive=/caminho/mgba-0.10.5.tar.gz` e `-Dbinjnes.source=/caminho/binjnes` para o Maven. Use os arquivos originais da revisão fixada no build. A janela requer uma sessão gráfica. [Opções de build](docs/INSTALADORES.md#build-com-código-fonte-local)

Se o CMake indicar ausência de `jni.h`, confira o caminho do Java em `mvn -v`. Defina `JAVA_HOME` para um JDK completo que contenha `bin/javac` e `include/jni.h`. No Linux Mint ou Ubuntu, o pacote `openjdk-21-jdk` fornece esses arquivos.

Para gerar o instalador no sistema de destino, use `mvn -Pinstaller clean verify`. Consulte [Instaladores](docs/INSTALADORES.md) para os pré-requisitos do `.deb` e do `.exe`.

## BIOS e boot ROM

Em **Arquivo → BIOS**, use **Selecionar BIOS do GBA…** ou **Selecionar boot ROM do GBC…**. O TouEmu grava cada caminho em `~/.emulador/config.properties`. O binário de GBA deve ter 16.384 bytes e o de GBC, 2.304 bytes. Se o arquivo estiver ausente ou for inválido, o rodapé informa a causa e o console usa a inicialização direta. O NES dispensa BIOS.

Consulte [BIOS](docs/BIOS.md) para nomes, ordem de busca, seleção de ZIPs e mensagens exatas.

## Abrir jogos e ajustar a imagem

Abra **Arquivo → Abrir ROM…** (`Ctrl+O`). Um ZIP com uma única ROM compatível abre diretamente. Com várias ROMs, o TouEmu pede que você escolha uma entrada. A entrada escolhida é lida em memória e tem limite de 64 MiB descompactados. Também é possível passar um caminho pela linha de comando.

```bash
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar "/caminho/Meu jogo.zip"
```

O rodapé mostra o console, o nome da ROM, os FPS quando há emulação em execução e o estado da BIOS. Em **Arquivo → Biblioteca…**, busque por nome ou console, marque seus favoritos e veja o tempo jogado. **Arquivo → Recentes** reabre os últimos oito jogos, inclusive entradas de ZIP.

Em **Tela**, escolha escala de 1× a 6×, proporção, escala inteira e tela cheia. Use os filtros **Pixel perfeito**, **Suavizado**, **Scanlines**, **Grade de LCD** ou **CRT**. O GB/GBC também oferece paletas de apresentação. Pelo mesmo menu, capture uma imagem PNG ou grave vídeo AVI ou áudio WAV. [Formatos de captura](docs/FORMATOS.md#captura-e-gravação)

## Estados, códigos e preferências

Use **Emulação → Estados salvos…** para gravar e carregar cinco slots por jogo, com miniatura e data. Em **Preferências**, ative o **Estado automático** para retomar ao reabrir a ROM. O mesmo menu oferece **Pausar ao perder o foco** e permite escolher português ou inglês. O idioma é aplicado ao reabrir o TouEmu.

Em **Emulação → Códigos de trapaça…**, edite a lista do jogo. Use Game Genie no NES e GameShark ou CodeBreaker no GBA e GB/GBC. [Estados e formatos de código](docs/FORMATOS.md#estados-e-save-de-bateria)

## Temas por console

Em **Preferências → Temas por console…**, escolha o visual de GBA, GB/GBC, NES, DS ou N64. O desktop aplica a escolha ao abrir a ROM. As prévias experimentais usam **DS · Polar** e **N64 · Grafite** por padrão. Edite as cores, importe um JSON com paleta, fonte, logo e ícone ou selecione **Retrô** para recuperar o visual original. [Formato JSON e como personalizar](docs/TEMAS.md)

## Áudio

Com um jogo aberto, use **Áudio** para ajustar volume, mudo, canais e taxa de amostragem. A taxa padrão é **48.000 Hz** e a alternativa é **44.100 Hz**. **Canais** mostra os geradores de som do console atual. Os ajustes são reaplicados ao reabrir o TouEmu.

## Controles

| Ação | Teclado | Gamepad padrão |
| --- | --- | --- |
| Direções | Setas | Direcional |
| A / B | Z / X | A / B |
| L / R | A / S | Ombros esquerdo / direito |
| Start / Select | Enter / Backspace | Start / Back |

Abra **Controles → Configurar e testar…** para remapear botões e atalhos, ajustar analógicos e testar a vibração. Escolha o console, jogador e perfil. **Salvar** atualiza `~/.emulador/controles.properties`. [Atalhos, perfis e testes](docs/ENTRADA.md)

## Multiplayer

Em **Emulação → Multiplayer local**, atribua os dois controles do NES ou abra o segundo cartucho para o cabo link do GBA e GB/GBC. Para jogar pela rede, use **Netplay experimental** com os mesmos cartuchos nos dois computadores. [Configuração da sala, atraso e compatibilidade](docs/MULTIPLAYER.md)

## Desenvolvimento

- [Arquitetura e integração de consoles](docs/ARQUITETURA.md)
- [GitHub Actions e publicação](docs/GITHUB-ACTIONS.md)
- [Histórico reconstruído](docs/CHANGELOG.md)
- [Estado do projeto e verificações](docs/ESTADO-DO-PROJETO.md)

O TouEmu e o binjnes usam licença MIT. O núcleo mGBA usa MPL 2.0. A fonte Pixelify Sans incluída usa SIL Open Font License 1.1. O leitor de temas usa Jackson Core, sob a licença Apache 2.0. [Licença do TouEmu](LICENSE) · [Código-fonte do mGBA 0.10.5](https://github.com/mgba-emu/mgba/tree/0.10.5) · [Código-fonte do binjnes](https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd) · [Licença da fonte](ui/src/main/resources/org/example/touemu/ui/font/OFL.txt) · [Jackson Core](https://github.com/FasterXML/jackson-core)
