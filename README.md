# TouEmu

> **TouEmu, o emulador da nostalgia**

Emulador em Java para Linux, Windows e Android. A interface desktop em Swing usa um tema retrô com evolução visual por geração e oferece uma moldura para cada console. As duas interfaces aceitam cartuchos soltos ou em ZIP. GBA e GB/GBC usam o núcleo nativo mGBA, e NES usa o binjnes. Nintendo DS, Nintendo 64, Nintendo GameCube e Nintendo 3DS têm núcleos experimentais próprios em Java.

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
| Game Boy Advance | `.gba`, `.agb` | Executa com BIOS ou inicialização direta |
| Game Boy / Game Boy Color | `.gb`, `.gbc`, `.dmg`, `.cgb`, `.sgb` | Executa com boot ROM ou inicialização direta |
| NES | `.nes`, `.ines` com cabeçalho iNES ou NES 2.0 | Executa cartuchos aceitos pelo binjnes. A cobertura de mapeadores ainda é parcial |
| Nintendo DS | `.nds`, `.srl` | Execução experimental por quadros completos, duas telas e toque no desktop e Android |
| Nintendo 64 | `.z64`, `.n64`, `.v64`, `.u64` | Execução experimental por quadros completos, quatro portas no desktop e controles virtuais no Android |
| Nintendo GameCube | `.iso`, `.gcm`, `.ciso`, `.gcz`, `.rvz`*, `.dol` (e `.nkit.iso` com aviso) | **Em desenvolvimento (não jogável)** — relógio real `486 MHz` (`TB = ciclos/12`), `DEC` por borda, `GekkoJit`, Flipper GX (Vulkan 1.1+ / OpenGL 3.3+ / Software, 11 formatos de textura + TLUT), Memory Card Slots A/B (YAGCD), save states e diagnóstico; ainda longe de gameplay (`~18–23%` de velocidade real em 4 núcleos e progressão pós-menu em trabalho) |
| Nintendo 3DS | `.3ds`, `.cci`, `.cia`, `.cxi`, `.3dsx` | **Em desenvolvimento (não jogável)** — relógio real `268,12 MHz`, ARM11 + `Arm11Jit`, NCCH/RomFS AES-128-CTR, núcleo com `ArbitrateAddress 0..4`, bloqueio real e escalonador preemptivo, `gsp::Gpu`, `y2r:u`, `dsp::DSP` Pipe 2, PICA200 (Vulkan 1.1+ / OpenGL 3.3+ / Software) e SaveData por metadados; ainda longe de gameplay (cenas 3D comerciais com tela preta / `~7 FPS`, aguardando Geometry Shader `GSH` e aceleração de JIT/GPU) |

Também é possível abrir `.bin` e `.rom` com cabeçalho válido de cartucho. O TouEmu [identifica o formato e ajusta a ordem dos bytes](docs/FORMATOS.md#cartuchos-aceitos) em memória, sem alterar o arquivo original.

![Tela inicial do TouEmu com o logo e os consoles disponíveis](docs/tela-inicial.png)

**Os instaladores e o JAR são gerados sem ROMs de jogos e sem arquivos de BIOS.** Use seus próprios cartuchos e BIOS. O histórico deste checkout ainda contém arquivos de BIOS rastreados pelo Git. Consulte o [estado do projeto](docs/ESTADO-DO-PROJETO.md) antes de preparar uma publicação.

## Como testar DS e N64

**O suporte é experimental.** Uma ROM com cabeçalho válido pode parar em uma instrução ainda sem suporte ou ficar sem imagem. No N64, a inicialização direta de cartuchos reconhecidos pode levar alguns segundos até o primeiro quadro visível. A PIF ROM é opcional. [Resultados e limites da execução](docs/ESTADO-DO-PROJETO.md#marco-3--nintendo-64-na-janela-principal)

**No desktop**, abra **Arquivo → Abrir ROM…** e escolha o cartucho. DS e N64 iniciam na janela principal. Use **Emulação → Pausar** e **Executar** para retomar. Consulte **Arquivo → BIOS → Verificar BIOS do DS…** se precisar do diagnóstico. [Testes e limites do DS](docs/ESTADO-DO-PROJETO.md#marco-2--nintendo-ds-na-janela-principal)

- **DS** — Use as setas, Z para A e X para B. Clique ou arraste na tela inferior. Em **Tela → Telas do DS**, escolha a disposição. No modo horizontal, o toque fica à direita. Em **Uma tela**, marque **Inverter telas** para usar o toque.
- **N64** — Pressione Enter para Start, Z para A e X para B. Use as setas ou W/A/S/D para mover o analógico, Shift para o gatilho Z e T/F/G/H para os botões C. O D-pad do gamepad também move o analógico, que alguns menus exigem. Em **Tela → Nintendo 64**, comece com 320 × 240 para melhor desempenho. O modo 640 × 480 exige mais processamento. A opção 16:9 estica a imagem. [Teclas e gamepads dos dois consoles](docs/ENTRADA.md#controles-de-ds-e-n64)

**No Android**, toque em **Abrir ROM**. A emulação começa automaticamente e avança quadros completos no ritmo do console. Gire o aparelho para mudar a posição das telas do DS ou use o analógico virtual do N64. O desempenho pode ficar abaixo do ritmo nativo em celulares mais lentos. [Controles e limites no Android](docs/ANDROID.md#nintendo-ds-e-nintendo-64-no-celular)

DS e N64 gravam [saves de bateria por cartucho](docs/FORMATOS.md#saves-de-ds-e-n64) automaticamente e também oferecem estados salvos (**Emulação → Estados salvos…**, **F5/F7**, estado automático) e rebobinagem (**F9**) na janela principal do desktop. Para usar EEPROM ou FlashRAM em vez da SRAM padrão, escolha **Preferências → Memória de novos cartuchos do N64** antes de abrir o jogo pela primeira vez. No desktop, para avançar 256 instruções por vez, ative o modo desenvolvedor do console antes de abrir a ROM. A janela experimental oferece captura, trapaças e multiplayer local. O netplay experimental já aceita dois jogadores de N64; DS pela rede ainda está indisponível.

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

No desktop, DS, N64, GameCube e 3DS usam por padrão uma única pasta externa `BIOS/` na raiz do projeto ou da instalação (conferida em **Arquivo → BIOS → Assistente de BIOS e chaves…**). Para trocar a pasta de um console, use **Arquivo → BIOS**. O DS aceita os três arquivos soltos ou lê diretamente `Nintendo DS Bios and Firmware.rar`. O GameCube valida `USA/EUR/JAP IPL.bin` soltos ou dentro de `GCN_BIOS.zip` (além de `dsp_rom.bin`/`dsp_coef.bin` opcionais). O 3DS lê `boot9.bin`/`boot11.bin` soltos ou dentro de `3ds.zip` (extraindo automaticamente os 20 slots KeyX de `boot9.bin`), `aes_keys.txt` (`generator`/`generatorConstant`) e `shared_font.bin` solto ou em `.zip` (ex.: `CTRPF-SP.zip`). O N64 inicia por software (HLE) e a PIF ROM é opcional. [Locais, nomes e tamanhos](docs/BIOS.md)

## Abrir jogos e ajustar a imagem

Abra **Arquivo → Abrir ROM…** (`Ctrl+O`). Um ZIP com uma única ROM compatível abre diretamente. Com várias ROMs, o TouEmu pede que você escolha uma entrada. A entrada escolhida é lida em memória e tem limite de 64 MiB descompactados. Também é possível passar um caminho pela linha de comando.

```bash
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar "/caminho/Meu jogo.zip"
```

Em **Arquivo → Biblioteca…**, busque por nome ou console, marque seus favoritos e veja o tempo jogado. **Arquivo → Recentes** reabre os últimos oito jogos, inclusive entradas de ZIP. Ao fechar a prévia de DS ou N64, a biblioteca soma o tempo em execução do cartucho principal. [Formatos, limites e leitura de arquivos](docs/FORMATOS.md)

Na janela principal, o rodapé mostra o console, a ROM, os FPS e eventuais avisos de BIOS. Em **Tela**, escolha escala de 1× a 6×, proporção, escala inteira e tela cheia. Use os filtros **Pixel perfeito**, **Suavizado**, **Scanlines**, **Grade de LCD** ou **CRT**. O GB/GBC também oferece paletas de apresentação. As prévias de DS e N64 usam o filtro, a escala e a proporção escolhidos antes da abertura. [Formatos de captura](docs/FORMATOS.md#captura-e-gravação)

## Estados, códigos e preferências

Para todos os sete consoles no desktop (GBA, GB/GBC, NES, DS, N64, GameCube e 3DS), use **Emulação → Estados salvos…** para gravar e carregar cinco slots por jogo, com miniatura e data, **F5/F7** para estado rápido e **F9** para rebobinar. Em **Preferências**, ative o **Estado automático** para retomar ao reabrir a ROM. O mesmo menu oferece **Pausar ao perder o foco**, **Evolução visual**, **Reduzir movimento** e permite escolher português ou inglês. O idioma é aplicado ao reabrir o TouEmu.

Em **Emulação → Códigos de trapaça…**, edite a lista do jogo. Use Game Genie no NES e GameShark ou CodeBreaker no GBA e GB/GBC. O DS aceita escritas simples de Action Replay, o N64 aceita GameShark, o GameCube aceita escritas Gecko/Action Replay (`00`/`02`/`04`) e o 3DS aceita escritas Gateway/AR (`0`/`1`/`2`). Nas prévias, use **Sessão → Trapaças…**. [Códigos aceitos](docs/FORMATOS.md#códigos-de-trapaça)

## Temas por console

Em **Preferências → Temas por console…**, escolha o visual de GBA, GB/GBC, NES, DS, N64, GameCube ou 3DS (incluindo **GameCube · Índigo**, **3DS · Aqua** e **Alto contraste**). O desktop aplica a escolha ao abrir a ROM com transição animada entre gerações. Edite as cores, importe um JSON com paleta, fonte, logo e ícone ou selecione **Retrô** para recuperar o visual original. [Formato JSON e como personalizar](docs/TEMAS.md)

## Áudio

No desktop, use **Áudio** para ajustar volume, mudo, canais, taxa de amostragem e a política **Áudio abaixo de 90%** (em GameCube e 3DS com relógio fiel ao hardware, o áudio é silenciado automaticamente abaixo de 90% de velocidade para evitar estalos, com opção para *Desacelerar o áudio* ou *Deixar como está*). A taxa padrão é **48.000 Hz** e a alternativa é **44.100 Hz**. **Canais** mostra os geradores de som do console atual. No DS, há 16 canais individuais. No N64, **AI** controla a saída estéreo inteira. Os ajustes são reaplicados ao reabrir o TouEmu.

## Controles

| Ação | Teclado | Gamepad padrão |
| --- | --- | --- |
| Direções | Setas | Direcional |
| A / B | Z / X | A / B |
| L / R | A / S ou Q / E no N64 | Ombros esquerdo / direito |
| Start / Select (quando disponível) | Enter / Backspace | Start / Back |

Abra **Controles → Configurar e testar…** para remapear botões e atalhos, ajustar analógicos e testar a vibração. Escolha o console, jogador e perfil. **Salvar** atualiza `~/.emulador/controles.properties`. [Atalhos, perfis e testes](docs/ENTRADA.md)

## Multiplayer

Em **Emulação → Multiplayer local**, atribua os dois controles do NES ou abra o segundo cartucho para o cabo link do GBA e GB/GBC. Esses consoles também oferecem **Netplay experimental** com os mesmos cartuchos nos dois computadores. O N64 tem uma sala experimental para dois jogadores, com o mesmo cartucho nos dois lados. [Configuração e limites](docs/MULTIPLAYER.md#criar-ou-entrar)

No desktop, use **Emulação → Multiplayer local → Atribuir controles…** para configurar até quatro portas no N64. Na prévia do DS, use **Sessão → Conectar segundo DS…** para testar a comunicação entre duas instâncias. [Limitações do multiplayer local de DS e N64](docs/MULTIPLAYER.md#multiplayer-local-experimental-de-ds-e-n64)

## Desempenho 3D, Vulkan nativo, perfis de hardware e diagnóstico

Nos consoles 3D (**DS, N64, GameCube e 3DS**), o TouEmu oferece aceleração por GPU via **Vulkan 1.1+ nativo** (GameCube e 3DS, via LWJGL Vulkan + VMA + Shaderc SPIR-V, com detecção automática e fallback seguro para OpenGL registrando o motivo), **OpenGL 3.3 / 4.4** (DS, N64, GameCube e 3DS, com buffers persistentes mapeados e modo de dois núcleos GPU) e **Software (Precisão)**, além de **recompilador dinâmico JIT** (Gekko, ARM11, VR4300 e ARM9/7) com ligação direta de blocos, *idle skipping* e leitura de disco mapeada em memória (`AsyncDiscReader`).

- **Vulkan 1.1+ nativo (`Preferências → Desempenho → Renderizador 3D`):** compila shaders GLSL 450 → SPIR-V em processo via LWJGL `shaderc` (sem incluir Vulkan SDK nos instaladores; o `.deb` declara apenas `libvulkan1, mesa-vulkan-drivers | vulkan-icd`), mantém cache SPIR-V e `VkPipelineCache` em disco, pré-compila variantes TEV especializadas em segundo plano com uber-shader imediato, agrupa chamadas de desenho por estado, mantém render pass aberto por superfície no 3DS e oferece a opção **Janela Vulkan direta (GLFW sem readback)**. Consulte [docs/ESTUDO-VULKAN.md](docs/ESTUDO-VULKAN.md) para detalhes técnicos e instruções opcionais do SDK de validação.
- **Relógio fiel ao hardware (GC e 3DS) e perfis automáticos (`HardwareProfile`):** GameCube (`486 MHz`, `TB = ciclos/12`) e 3DS (`268,123480 MHz`) rodam com orçamento real de ciclos (sem *underclocking* artificial; apenas `CPI = 1,0` configurável) e exibem sempre a porcentagem real de velocidade na barra de status. O perfil automático **`i3 + RX 580`** ajusta resolução interna `2×`, filtragem leve, modo de dois núcleos GPU e `1` worker de fundo no desktop (com perfis leves `1×` no Android). Os instaladores `.deb` e `.exe` empacotam apenas os binários LWJGL da própria plataforma, incluem teste de fumaça headless (`--smoke-test`) e aplicam as flags JVM medidas em 4 núcleos (`-Xms256m -Xmx3g -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:+TieredCompilation -Dtouemu.dualcore.gpu=true`, usando `-Dsun.java2d.xrender=true` no Linux em vez de `-Dsun.java2d.opengl=true`).
- **Telemetria e Modo Desenvolvedor (GC/3DS):** pressione **`F8`** para o gráfico empilhado de 9 etapas por quadro (tempo real da GPU via `VK_QUERY_TYPE_TIMESTAMP` ou `GL_TIME_ELAPSED`), **`Ctrl+Shift+M`** para marcar uma cena problemática (em `~/.emulador/cenas-problematicas/`) e **`Ctrl+Shift+D`** (quando ativado em **Preferências → Desempenho → Modo desenvolvedor**, custo desprezível quando desligado) para inspecionar logs de serviços/SVCs/GX, contadores "não suportado", visualizador de texturas, avanço chamada a chamada, rastreador de entrada em tempo real, detector de travamento, estado da fila GSP e botão **Copiar relatório de diagnóstico**. [Relatório completo de desempenho](docs/DESEMPENHO.md) · [Compatibilidade por console](docs/COMPATIBILIDADE.md)

## Desenvolvimento

- [Arquitetura e integração de consoles](docs/ARQUITETURA.md)
- [GitHub Actions e publicação](docs/GITHUB-ACTIONS.md)
- [Histórico reconstruído](docs/CHANGELOG.md)
- [Estado do projeto e verificações](docs/ESTADO-DO-PROJETO.md)

O TouEmu (pacote raiz `org.emu`) e o binjnes usam licença MIT. O núcleo mGBA usa MPL 2.0 (incluindo `blip_buf` sob LGPL-2.1 e `inih` sob BSD-3-Clause). A fonte Pixelify Sans usa SIL OFL 1.1, o Jackson Core usa Apache 2.0, o LWJGL usa BSD-3-Clause (com GLFW/SDL3 zlib, VMA MIT e shaderc Apache-2.0) e o Junrar (somente desktop) usa a UnRAR License (somente descompressão). Consulte o inventário completo e as obrigações por plataforma em [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md). [Licença do TouEmu](LICENSE) · [Código-fonte do mGBA 0.10.5](https://github.com/mgba-emu/mgba/tree/0.10.5) · [Código-fonte do binjnes](https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd) · [Licença da fonte](ui/src/main/resources/org/emu/ui/font/OFL.txt)
