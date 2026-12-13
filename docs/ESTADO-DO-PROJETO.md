# Estado do projeto

Atualizado em 13 de dezembro de 2026, na Parte 3, fase 7.

## Como validar a Parte 3, fase 7

1. No Linux ou Windows, execute `mvn -Pinstaller clean verify` com o JDK 21. Instale o pacote de `ui/target/installers/` e abra um cartucho de teste de DS e um de N64. Inclua um ZIP com vários jogos.
2. Na prévia de cada console, clique em **Executar**, aguarde alguns segundos, pause e feche. Em **Arquivo → Biblioteca…**, busque por `DS` ou `N64`, confira o tempo em execução e marque um favorito. Use **Arquivo → Recentes** para reabrir a mesma entrada do ZIP.
3. Altere a disposição das telas no DS. No N64, abra **Sessão → Atribuir controles…**, conecte a segunda porta e escolha um acessório. Feche e reabra as prévias para conferir as escolhas. A identificação temporária do gamepad não é salva.
4. Em `android/`, execute `./gradlew :app:testDebugUnitTest :app:assembleDebug`. Em um dispositivo de teste com Android 13 ou superior, instale o APK e use **Abrir ROM**. No DS, teste o toque embaixo e, após girar, à direita. No N64, teste analógico, direcional, A, B, Z e botões C. Com um cartucho que grave dados, pause o app, volte e reabra a ROM para conferir o save. [Instalação e limites no Android](ANDROID.md#nintendo-ds-e-nintendo-64-no-celular)

**Verificado no Linux.** O Maven com JDK 21 passou nos 64 testes, sem falhas ou testes ignorados. Os testes cobriram favoritos, identificação da entrada de ZIP e tempo de jogo. O JAR extraído do `.deb` amd64 é idêntico ao entregue ao jpackage e contém os dois módulos e os dois temas. Em Xvfb, as prévias com cartuchos sintéticos apareceram na biblioteca e contabilizaram apenas o tempo em execução. Ao reabrir o N64, a segunda porta continuou conectada com o Controller Pak selecionado.

**Verificado no Android.** Os quatro testes de unidade passaram. O lint registrou quatro avisos e nenhum erro. A compilação com R8 incluiu ambos os núcleos. O APK universal e os três APKs por arquitetura passaram no `apksigner` com chave de teste e no `zipalign` de 16 KiB. Em Android 13 virtual x86-64, o universal instalou e abriu cartuchos sintéticos soltos e em ZIP. O DS respondeu ao toque e à soltura, com as duas telas lado a lado ao girar. O N64 respondeu ao analógico e ao botão A.

**Parcial e não verificado.** Os dois consoles seguem experimentais. Os testes usam programas sintéticos e não demonstram compatibilidade comercial nem velocidade real. Faltam validar o novo workflow no GitHub, o `.exe` em Windows, aparelhos ARM, gamepads físicos, áudio e desempenho no celular. A biblioteca e os temas ficam no desktop. No Android a sessão é individual e o suporte a saves segue os tipos da fase 5.

## Como validar a Parte 3, fase 6

1. Execute `mvn clean verify` com um JDK completo e abra o JAR com dependências em `ui/target`.
2. Em **Preferências → Temas por console…**, aplique **DS · Polar** ao DS e **N64 · Grafite** ao N64. Sem um jogo aberto, confira logo, ícone, menus e moldura. Edite uma cor, salve uma cópia, aplique e reabra o aplicativo. Confira a associação por console e teste exportar e importar o JSON.
3. Abra um cartucho de teste de cada console. Confira as quatro portas coloridas do N64. No DS, alterne vertical, horizontal, tela única e inversão. O toque deve seguir a tela inferior física e ignorar a dobradiça. Se um jogo de NES já estiver em andamento, confira se os menus recuperam as cores anteriores ao fechar a prévia.

**Verificado no Linux.** O Maven com JDK 21 passou em 63 testes, sem falhas ou testes ignorados. Os testes cobriram os temas incluídos no JAR, cópias editadas, exportação e reimportação com imagens, persistência, volta ao retrô, os cinco filtros, os limites do toque e as dimensões do quadro capturado. Em Xvfb, com cartuchos sintéticos, foram conferidos o seletor, a troca automática, as duas telas iniciais, os três layouts do DS e a restauração dos menus ao retornar ao NES.

**Não verificado.** Aparência no Windows e interação com jogos comerciais. Os temas são do desktop. DS e N64 permanecem experimentais, com as limitações das fases anteriores. [Temas por console](TEMAS.md)

## Instalação do APK v0.2.0

- **Verificado em 13/12/2026.** Os quatro APKs da [Release v0.2.0](https://github.com/SilvioSFS/TouEmu-MultiConsoles-emulator/releases/tag/v0.2.0) conferem com `SHA256SUMS.txt`. O `apksigner` validou a assinatura v2 com o mesmo certificado nos quatro. O `zipalign -c -P 16 4` passou em todos. O `aapt2` confirmou versão 0.2.0, código 2001, mínimo 33 (Android 13) e alvo 37. O universal contém as duas bibliotecas nativas para ARM64, ARMv7 e x86-64.
- **Verificado em Android virtual.** Em um dispositivo Android 13 x86-64 limpo, `adb install` do APK universal retornou `Success`. A atividade principal abriu e exibiu a tela inicial. A instalação via ADB não exercita as permissões do navegador para abrir APKs.
- **Não verificado no Motorola.** Foi relatada falha na primeira instalação. Sem o modelo, a versão do Android, o arquivo exato e o erro do instalador, a causa permanece indeterminada. O teste não cobre celulares ARM nem execução de jogos. O APK e o nível mínimo de Android foram mantidos. [Diagnóstico de instalação](ANDROID.md#se-o-apk-não-instalar)

## Release automática a partir de main

- **Verificado localmente.** O script calculou `v0.1.0` para a primeira publicação elegível. A partir de `v0.1.0`, `fix:` calculou `v0.1.1`, `feat:` calculou `v0.2.0`, e um commit com `!` calculou `v1.0.0`. Também foram exercitados `BREAKING CHANGE:`, a combinação de commits, `[skip release]`, commits sem incremento e versões fora do histórico do commit em execução.
- **Verificado localmente.** O Maven com JDK 21 passou em 51 testes e produziu um `.deb` amd64 com versão `2.3.4-1` e metadados da aplicação `2.3.4`. O Gradle compilou o APK universal e os três APKs por ABI com `versionName=2.3.4` e `versionCode=2003005`. O `apksigner` verificou os quatro com chave descartável, e o conteúdo nativo correspondeu a cada ABI.
- **Verificado localmente.** A simulação do job de Release conferiu os seis instaladores e o manifesto, rejeitou checksums divergentes e exercitou a criação, retomada e proteção de Releases já publicadas. O passo Android falhou com os nomes dos Secrets ausentes. O `actionlint` 1.7.12 aprovou o restante do YAML ao ignorar apenas o diagnóstico de `queue: max`, chave presente na documentação oficial do GitHub e ainda ausente do schema dessa versão do linter. [Fila de concorrência do Actions](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#example-queueing-multiple-pending-runs)
- **Verificado no GitHub.** Após restaurar o vínculo com o ambiente `TouEmu`, a consulta à última Release retornou `v0.2.0` no commit `0bca20c` com os quatro APKs assinados, o DEB, o EXE e o manifesto de hashes. [Checklist do primeiro push](GITHUB-ACTIONS.md#conferir-o-primeiro-push)

## Como validar a Parte 3, fase 5

| Recurso | DS | N64 |
| --- | --- | --- |
| Controles | **Experimental.** D-pad, A/B/X/Y, L/R, Start/Select e toque por mouse. Leitura de `KEYINPUT` e `EXTKEYIN` verificada com ROM sintética | **Experimental.** Quatro portas Joybus, analógico, gatilho Z, botões C, Controller Pak e Rumble Pak. Os testes cobriram consulta das quatro portas, leitura e escrita por bloco e mudança de estado do motor |
| Saves de bateria | EEPROM de 512 bytes em disco | SRAM de 32 KiB e dados dos quatro Controller Paks em disco. O arquivo é específico da ROM |
| Multiplayer local | Dois DS na mesma janela, com transporte de quadros Wi-Fi sem criptografia entre os buffers dos dois ARM7 | Até quatro jogadores no mesmo computador, com porta, gamepad e acessório configuráveis na prévia |
| Cheats | Action Replay, escritas incondicionais de 8, 16 e 32 bits na RAM principal | GameShark, escritas incondicionais de 8 e 16 bits na RDRAM |
| Captura e velocidade | PNG, vídeo AVI, áudio WAV e lote de instruções 2× enquanto o atalho de avanço está pressionado | As mesmas opções da prévia |

1. Rode `mvn clean verify`, abra o JAR de `ui/target` e use **Controles** para configurar os perfis do console e dos jogadores.
2. Abra uma ROM de teste. Na janela experimental, use **Sessão → Atribuir controles…**. No N64, marque **Conectado** nas portas adicionais e escolha **Controller Pak** ou **Rumble Pak**. No DS, use **Sessão → Conectar segundo DS…** e escolha o segundo `.nds`.
3. Use **Executar**. O save do cartucho principal é carregado ao abrir, gravado ao fechar se mudou e pode ser gerenciado em **Sessão**. O save do segundo DS é volátil. As opções PNG, AVI e WAV ficam no menu **Captura**.

No Linux, o Maven passou com **60 testes**. Os testes confirmaram transferência local entre os buffers Wi‑Fi de dois DS, interrupção do ARM7, quatro portas do N64, saves reabertos em novas instâncias e escritas de cheats nas ordens de bytes corretas. Em Xvfb, a janela abriu e desconectou o segundo DS, exibiu a atribuição das quatro portas do N64 e produziu PNG nos dois consoles, AVI no DS e WAV no N64.

Save states, rebobinagem e netplay de DS/N64 estão **pendentes**. A rede local do DS ainda carece de beacons, pareamento, comandos oficiais de multiplayer e temporização do rádio. Tipos de save além dos descritos, compatibilidade dos Controller Paks com jogos reais, gamepads e vibração físicos, ROMs comerciais, Windows e Android estão **não verificados**. [Multiplayer experimental](MULTIPLAYER.md#multiplayer-local-experimental-de-ds-e-n64) · [Manual de dispositivos SI](https://ultra64.ca/files/documentation/online-manuals/man/pro-man/pro26/26-01.html) · [Registradores do DS](https://mgba-emu.github.io/gbatek/)

## Como validar a Parte 3, fase 4

| Console | Áudio experimental | Limitações |
| --- | --- | --- |
| DS | Mixagem estéreo dos 16 canais, PCM8, PCM16, IMA-ADPCM, timbres quadrados e ruído. Volume e pan por voz, temporizador e loop | **Parcial.** As formas PCM8, PCM16, ADPCM e onda quadrada foram verificadas. Ruído, captura do hardware e modos especiais de roteamento do mixer carecem de verificação ou implementação |
| N64 | AI com dois slots de DMA, saída PCM16 estéreo, divisor de frequência NTSC e interrupção de conclusão. Um programa escalar sintético do RSP escreveu PCM em DMEM, e os testes transferiram esse PCM para RDRAM e AI | **Parcial.** Microcódigos comerciais do RSP e operações vetoriais, temporização precisa e frequências PAL/MPAL estão pendentes |

1. Execute `mvn clean verify` e abra o JAR em `ui/target`.
2. Carregue uma ROM de teste que programe os registradores de som. Na janela **Console experimental**, clique em **Executar**. A prévia usa a cadência do desktop para produzir PCM enquanto avança lotes de instruções.
3. Em **Áudio**, teste volume, mudo, 44.100 e 48.000 Hz, e desative um canal que a ROM esteja usando. No N64, **AI** controla a saída estéreo inteira. No DS, os canais individuais aparecem de 0 a 15.

No Linux, o Maven passou com **55 testes**. Em Xvfb, os dois cartuchos sintéticos produziram PCM com sinal em um mixer de captura Java Sound. Audição em hardware, latência, sincronismo com jogos, Windows, Android e ROMs comerciais estão **não verificados**. [Registradores de som do DS](https://mgba-emu.github.io/gbatek/) · [Manual de áudio do N64](https://ultra64.ca/files/documentation/online-manuals/man-v5-1/tutorial/audio/1/1_1.htm)

## Como validar a Parte 3, fase 3

| Console | Vídeo experimental verificado | Limitações |
| --- | --- | --- |
| DS | Duas telas físicas de 256 × 192, VRAM direto no motor A, camadas de tiles 4/8 bpp no modo 0 dos motores A e B, triângulos sem textura e ADC de toque pelo SPI do ARM7 | **Parcial.** Faltam sprites, modos afins, efeitos de composição, parte dos bancos VRAM, comandos 3D por FIFO, transformações, texturas e sincronismo com o vídeo do console |
| N64 | VI com leitura de RDRAM em RGBA5551 ou RGBA8888, saída de 320 × 240 e preenchimento por retângulos via RDP por software | **Parcial.** Faltam triângulos, texturas, combinador do RDP, entrelaçamento e temporização do VI |

1. Rode `mvn clean verify` e abra o JAR de `ui/target`.
2. Abra uma ROM de teste que configure o vídeo do DS ou do N64. Na janela **Console experimental**, use **Avançar 256 instruções** ou **Executar**. A janela reaproveita o filtro, a proporção e as opções de escala do menu **Tela**. **Executar** avança lotes de instruções, com cadência própria da prévia.
3. No DS, alterne **Vertical**, **Horizontal**, **Uma tela** e **Inverter telas**. Clique ou arraste sobre a tela inferior física. Em uma tela, use **Inverter telas** para exibir a tela sensível ao toque.

O build Linux passou com **51 testes**. Em Xvfb, a janela abriu ROMs sintéticas, exibiu as cores esperadas e alternou o layout e a inversão do DS. Os testes Maven também cobriram triângulo do DS, leitura das coordenadas de toque pelo ARM7 e retângulos do N64 nos dois formatos de cor. Jogos comerciais, ROMs externas, Android, Windows e OpenGL estão **não verificados** nesta fase. [Referência de vídeo do DS](https://mgba-emu.github.io/gbatek/) · [Manual de programação do RDP](https://ultra64.ca/files/documentation/nintendo/Nintendo_64_Programming_Manual_NU6-06-0030-001G_HQ.pdf)

O workflow de Releases passou no `actionlint`. Uma simulação local verificou a prévia de `main`, a publicação de uma tag `v*` e a reexecução com os três instaladores já publicados. A execução remota do workflow atualizado está **não verificada**. [Publicação pelo GitHub Desktop](GITHUB-ACTIONS.md#verificar-a-execução)

## Como validar a Parte 3, fase 2

| Console | Implementado e exercitado com cartuchos sintéticos | Limitações |
| --- | --- | --- |
| DS | Boot direto das seções ARM9 e ARM7, subconjunto ARM/Thumb, alternância 2:1, RAM principal espelhada, FIFO, DMA imediato, timers e sinalização de interrupções em IF, leitura do cabeçalho do cartão e EEPROM de 512 bytes em memória | **Parcial.** Faltam instruções, modos privilegiados, entrega de IRQ ao processador, temporização precisa e DMA por evento, boot por BIOS, criptografia do cartão, outros tipos de EEPROM e Flash |
| N64 | Boot HLE mínimo, subconjunto inteiro do VR4300 com delay slot, RDRAM, segmentos diretos, TLB com escrita indexada, DMA em PI, SI e SP, RSP escalar com BREAK, registrador de interrupções MI e SRAM de 32 KiB em memória | **Parcial.** Faltam instruções e exceções completas, FPU, temporização e cache, vetores do RSP, protocolo PIF, EEPROM de 4/16 Kbit, FlashRAM e Controller Pak. VI e AI expõem registradores, com vídeo e áudio pendentes |

Os saves desses dispositivos sobrevivem ao reset da mesma instância. A persistência em disco e a identificação automática do tipo de save estão pendentes. Na interface, DS e N64 ainda abrem no diálogo de inspeção. BIOS reais em execução, ROMs externas de domínio público, jogos comerciais, Windows e Android estão **não verificados** nesta fase.

No Linux, `mvn clean verify` passou com **47 testes**, incluindo seis cartuchos sintéticos gerados em diretório temporário. Para rodar apenas esses seis, use `mvn -pl ui -am -Dtest=ExperimentalCpuTest -Dsurefire.failIfNoSpecifiedTests=false test`. [Arquitetura ARM](https://documentation-service.arm.com/static/5f8dacc8f86e16515cdb865a) · [Manual NEC VR4300](https://n64dev.org/p/U10504EJ7V0UMJ1.pdf)

## Downloads e APK universal

O README aponta para os instaladores da última Release. Localmente, `assembleRelease` e `assembleDebug` geraram um APK por variante. O `apksigner` verificou ambos, e o conteúdo de cada APK inclui as bibliotecas para ARM64, ARMv7 e x86-64. O release local usou uma chave de teste. O `actionlint` validou o workflow. A publicação no GitHub e a instalação em aparelho estão **não verificadas**.

## Como validar a Parte 3, fase 1

Na fase 1, os módulos passaram a implementar os contratos do core para inspeção. Para o estado atual da execução de instruções e memória, veja a fase 2 acima.

1. Com um JDK completo, rode `mvn clean verify` e abra a interface pelo JAR em `ui/target`.
2. Em **Arquivo → BIOS**, escolha a pasta de firmware de cada console. Para o DS, extraia os três arquivos do RAR em uma pasta externa ao projeto. Para o N64, use uma pasta vazia para conferir o aviso de PIF ausente, ou uma pasta com `pif.rom` de 1.984 bytes. O arquivo `Z64 BIOS.7z` contém firmware do acessório Mr. Backup Z64. [Nomes e tamanhos](BIOS.md#firmware-experimental-de-nintendo-ds-e-nintendo-64)
3. Abra uma ROM de teste `.nds`, `.z64`, `.n64` ou `.v64`, solta ou em ZIP. Confira o diálogo de inspeção e o diagnóstico do firmware. O carregador exige um cabeçalho válido, com CRC no DS, e conserva os limites de 128 MiB para ROM solta e 64 MiB por ROM dentro de ZIP. Esses limites excluem alguns cartuchos de DS.

O Maven concluiu `clean verify` no Linux com **41 testes aprovados**. Em Xvfb, o diálogo do DS aceitou os três arquivos extraídos do RAR fornecido e o do N64 sinalizou a ausência da PIF. Ambos usaram cartuchos sintéticos. A compilação Java de debug no Android passou. Instaladores, execução em aparelho Android, Windows e jogos comerciais estão **não verificados** nesta fase.

## GBA, GB/GBC e NES

| Recurso | GBA | GB/GBC | NES | Evidência |
| --- | --- | --- | --- | --- |
| Abrir e validar ROM solta | Funcionando | Funcionando | Funcionando | FireRed no GBA e cartuchos sintéticos para GBC e NES em testes Linux. `RomLoader` verifica extensão e cabeçalho |
| Abrir ROM em ZIP | Funcionando | Funcionando | Funcionando | FireRed em ZIP verificado anteriormente no Linux. Na etapa 1, a janela executou o cartucho sintético de NES em um ZIP. GB/GBC usa o fluxo comum de `RomLoader` |
| Lista de escolha para ZIP com várias ROMs | Funcionando | Funcionando | Funcionando | Fluxo comum confirmado por leitura de `EmulatorWindow` e `RomLoader` |
| Configurar e executar a BIOS ou boot ROM | Funcionando | Funcionando | Não se aplica | Reset em `0x00000000` verificado para GBA e GBC. O NES usa `BootRom.notRequired()` |
| Inicializar a CPU pelo cartucho sem BIOS | Funcionando | Funcionando | Funcionando | Inicialização direta exercitada nos três consoles com cartuchos sintéticos. O teste de NES executa instruções 6502 que configuram o vídeo e a APU |
| Executar quadros e desenhar o jogo | Funcionando | Funcionando | Parcial | GBA/GBC foram testados anteriormente com firmware e inicialização direta. Para NES, a CPU, a PPU e a APU rodaram com um cartucho NROM sintético. A cobertura de outros mapeadores ainda precisa de testes |
| Tela retrô, moldura, escala, filtros e scanlines | Funcionando | Funcionando | Funcionando | Validados na janela em testes anteriores. Na etapa 1, o NES forneceu imagem gerada pela PPU ao componente de vídeo |
| Rodapé com console, nome da ROM, avisos de BIOS e FPS | Funcionando | Funcionando | Funcionando | A Parte 1 oculta a linha de confirmação quando o firmware é aceito. O teste anterior da janela observou o indicador de FPS nos três consoles |
| Teclado configurável e integração com o jogo | Funcionando | Funcionando | Funcionando | Entradas entregues ao mGBA e às duas portas do binjnes. Dois conjuntos de teclas foram verificados na janela com NES sintético |
| Gamepads, perfis e teste visual | Parcial | Parcial | Parcial | SDL3 testado com gamepad padronizado e joystick genérico virtuais. Testes cobriram conexão, desconexão, direcional, gatilho, persistência e remapeamento. Xbox, PlayStation, Switch Pro e genéricos físicos **não verificados** |
| Vibração | Parcial | Parcial | Parcial | Pulso confirmado pelo retorno de um controle virtual SDL. Um cartucho sintético MBC5 confirmou o sinal do mGBA em GB/GBC. Motores físicos e sinal de cartuchos de GBA **não verificados** |
| Atalhos configuráveis do aplicativo | Parcial | Parcial | Funcionando | Teste da janela com NES sintético exercitou avanço, rebobinagem, pausa, menu, tela cheia, estado rápido, PNG e remapeamento. A desconexão do controle virtual liberou a rebobinagem. A janela com GBA e GB/GBC nesta etapa e o uso de gamepads físicos estão **não verificados** |
| Perfis de jogador durante a partida | Parcial | Funcionando | Funcionando | Perfis 1 e 2 usados pelo multiplayer local. Atribuição e desconexão verificadas com controle virtual no NES. Tela dividida verificada em GB/GBC. A janela de GBA e os controles físicos estão **não verificados** |
| Multiplayer local de NES | Não se aplica | Não se aplica | Funcionando | As duas portas foram lidas separadamente por cartucho sintético. O binjnes desta versão expõe duas portas e carece de Four Score |
| Cabo link local | Funcionando | Funcionando | Não se aplica | Os cartuchos sintéticos de GBA trocaram palavras no modo multiplayer. Os de GB/GBC trocaram bytes com cada lado fornecendo o clock. Jogos comerciais e outros modos de SIO seguem **não verificados** |
| Netplay experimental | Parcial | Parcial | Parcial | TCP no loopback com atraso negociado e comparação periódica de estados. Duas janelas em JVMs independentes passaram de 180 quadros em cada console. O NES interrompeu uma divergência induzida. Internet, jogos comerciais e Windows **não verificados** |
| PCM e controle por canal | Funcionando | Funcionando | Funcionando | Testes isolaram os seis canais do GBA, os quatro do GBC e os cinco do NES, e mediram a contagem de amostras a 44.100 e 48.000 Hz |
| Menu e saída Java Sound | Parcial | Parcial | Parcial | PCM capturado por uma saída ALSA virtual no Linux. A janela foi testada com volume, mudo, canais, troca de taxa, pausa, retomada e reset |
| Audição em dispositivo físico, estalos e atraso perceptível | Não verificado | Não verificado | Não verificado | O dispositivo virtual comprova a entrega do PCM. A audição, a latência com hardware real e o comportamento no Windows continuam pendentes |
| Velocidade de 0,5×, 2×, 4×, 8× e sem limite | Funcionando | Funcionando | Funcionando | Cadência medida no loop de emulação no Linux com cartuchos sintéticos. O modo sem limite executou mais quadros que 8× nos três consoles |
| Modos segurar e alternar na janela principal | Parcial | Parcial | Parcial | O modo segurar foi exercitado na janela com NES sintético. A alternância tem teste de interface com sinais simulados. A entrada com controles físicos **não verificada** |
| Áudio no avanço rápido | Parcial | Parcial | Parcial | **Acelerado** é o padrão. A saída ALSA virtual do GBA recebeu PCM em 1×, 2×, 4×, 8×, sem limite e de volta a 1× na mesma sessão, com **Mudo** silencioso. Audição em hardware e saída acelerada de GB/GBC e NES **não verificadas** |
| Rebobinagem em memória | Funcionando | Funcionando | Funcionando | Testes restauraram a imagem e confirmaram a retomada a partir do estado anterior nos três núcleos. O histórico descartou estados antigos e respeitou a redução do limite. Jogos comerciais, rebobinagem durante o boot da BIOS e compatibilidade ampla de mapeadores **não verificados** |
| Estados persistentes com miniatura e estado automático opcional | Parcial | Parcial | Funcionando | Cinco slots por ROM e um slot automático. Os três núcleos restauraram o estado de um arquivo em uma nova instância. Os testes de NES também conferiram miniaturas e rejeitaram dados corrompidos. O autosave pela janela em GBA e GB/GBC está **não verificado** |
| Save de bateria `.sav` | Parcial | Parcial | Parcial | O core calcula o caminho do arquivo. A sessão de jogo ainda carece de integração para ler e gravar `.sav` de forma independente |
| Biblioteca, favoritos, recentes e tempo jogado | Parcial | Parcial | Funcionando | Persistência por SHA-256 da ROM, incluindo a origem ZIP. Busca, favoritos e registro de tempo foram exercitados na janela do NES no Linux. Os testes também recuperaram a entrada de um ZIP e preservaram alterações de duas instâncias da biblioteca. A reabertura pela janela de entradas ZIP de GBA e GB/GBC está **não verificada** |
| Códigos de trapaça | Parcial | Parcial | Parcial | Cartuchos sintéticos exercitaram GameShark e CodeBreaker no mGBA e Game Genie com byte de comparação no binjnes. Compatibilidade com outros tipos de código, mapeadores e jogos comerciais **não verificada**. [Decodificação do Game Genie](https://tuxnes.sourceforge.net/gamegenie.html) · [mGBA 0.10.5](https://github.com/mgba-emu/mgba/tree/0.10.5/src) |
| Captura PNG e gravação AVI ou WAV | Parcial | Parcial | Funcionando | PNG verificado na etapa 3. Na etapa 6, os testes de NES geraram WAV PCM e AVI com quadros MJPEG. Os arquivos gravados pela janela foram decodificados no Linux. A gravação com GBA e GB/GBC está **não verificada** |
| Escala inteira, proporção, filtros e paleta GB/GBC | Parcial | Parcial | Parcial | A janela do NES executou as opções CRT e 4:3 e persistiu a seleção. Comparação visual dos filtros e das paletas em hardware e Windows **não verificada** |
| Preferências, idioma e pausa por foco | Parcial | Parcial | Parcial | Configurações desktop persistem em `desktop.properties`. A janela do NES foi exercitada em inglês e pausou ao perder o foco. Alguns diagnósticos de falha continuam em português |
| Temas JSON e contraste dos menus | Funcionando | Funcionando | Funcionando | A janela no Linux trocou as cores e o ícone a cada ROM e manteve a escolha ao reabrir. A importação, edição de cores e exportação foram exercitadas em Xvfb. Os testes renderizaram submenus e opções selecionadas com Metal e Nimbus. A aparência no Windows está **não verificada** |

## Build executado

**`mvn -Pinstaller clean verify` passou nos cinco módulos no Linux x86-64, com 37 testes e zero falhas.** O build da etapa 8 usou JDK 21 completo em cópia temporária, com verificação de SHA-256 dos fontes nativos. O `jdeps` encontrou apenas `java.base` e o próprio `core` como dependências dos módulos compartilhados. A janela desktop já havia sido exercitada na etapa 7 em Xvfb. O build no Windows está **não verificado**.

O erro original de JNI foi reproduzido com o Java 21 de `/usr/lib/jvm/java-21-openjdk-amd64`, usado pelo Maven quando `JAVA_HOME` está vazio nesta máquina. Esse caminho carece de `include/jni.h`. O CMake passou a informar o caminho selecionado e pedir um JDK completo. A versão de Java usada pelo Maven aparece em `mvn -v`.

```bash
mvn -B -ntp clean verify
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar
```

| Recurso compartilhado | Estado | Evidência |
| --- | --- | --- |
| Build Maven e bibliotecas nativas no Linux x86-64 | Funcionando | `clean verify` gerou as classes, `libtouemu_mgba.so`, `libtouemu_nes.so` e o JAR com dependências |
| Pacote `.deb` | Funcionando | `dpkg-deb` confirmou pacote `touemu`, versão `0.1.0-1` e arquitetura `amd64`. O lançador do pacote extraído respondeu a `--help` |
| Pacote `.exe`, assistente e atalhos | Parcial | A primeira execução do GitHub Actions falhou no `FindJNI` do CMake 4.5 ao ler as barras invertidas do caminho do JDK. A configuração normaliza o caminho e ativa `CMP0219` onde disponível. A geração e a instalação no Windows seguem **não verificadas** |
| APK Android e assinatura | Parcial | O universal da v0.2.0 abriu em Android 13 virtual x86-64. Aparelhos ARM e controles físicos estão **não verificados** |
| Publicação automática pelo GitHub | Verificada na v0.2.0 | A Release pública contém os seis instaladores e o manifesto de hashes |
| Exclusão de arquivos locais e de build no Git | Parcial | O `.gitignore` agora fica na raiz. O levantamento inicial encontrou quatro arquivos de BIOS e 3.065 entradas rastreadas em `target/`, incluindo 157 ROMs de teste dos fontes extraídos do mGBA |

Para validar o áudio em hardware, abra um jogo próprio de cada console com música e efeitos. Alterne volume, mudo, canais e taxa em **Áudio**. Pause, retome e resete durante a reprodução. Observe se o som acompanha as ações e se surgem estalos ou interrupções durante alguns minutos de jogo. Para compilar com os fontes já baixados, use as opções locais descritas em [Instaladores](INSTALADORES.md#build-com-código-fonte-local).

O suporte de NES permanece **parcial**. O binjnes rejeita mapeadores fora da sua cobertura e a ponte rejeita tamanhos NES 2.0 codificados por expoente. Os interruptores de canal do NES cobrem os cinco geradores da APU. **Mudo** também silencia áudio de expansão de cartucho. A compatibilidade de jogos comerciais de NES, a compilação no Windows e o áudio em hardware real permanecem **não verificados** nesta etapa.

## Como validar a etapa 2

1. Compile com `mvn -B -ntp clean verify` e abra o JAR com dependências. Use um jogo próprio de cada console em um trecho com movimento e som.
2. Em **Emulação → Velocidade → Taxa de avanço rápido**, compare **2×**, **4×**, **8×** e **Sem limite**. Segure **F6** ou **R3** para acelerar e solte para voltar. Em **Atalho de avanço rápido → Alternar**, confirme que cada novo toque liga ou desliga o avanço. O item **Avanço rápido (liga/desliga)** também alterna pelo menu.
3. Use **F8** ou **Câmera lenta (0,5×)**. Compare os FPS do rodapé com os de 1×. As taxas são alvos e dependem do custo de emular cada jogo. Em **Áudio no avanço rápido**, compare **Mudo** e **Acelerado**. No modo sem limite, o áudio acompanha a velocidade medida.
4. Jogue por alguns segundos e segure **F9** ou **L3**. Observe o jogo voltar em passos de até quatro quadros e parar ao atingir o estado mais antigo. Solte o atalho e confirme que é possível seguir daquele ponto. Repita após pausar e retomar, após resetar e após trocar de cartucho.
5. Compare **16 MiB** com **64 MiB** em **Memória da rebobinagem**. Selecione **Desligada** e confirme que o atalho fica inativo. O padrão é **64 MiB** e a escolha é persistente. O limite conta os dados dos estados mantidos em RAM.

Os atalhos do gamepad usam os cliques dos analógicos direito e esquerdo. Controles genéricos usam os índices 10 e 9. Se uma tecla ou um botão já estiver mapeado para uma ação do jogo, ela tem prioridade. A rebobinagem suspende o áudio e retoma do ponto escolhido. Resetar ou carregar outro cartucho limpa o histórico.

## Como validar a etapa 3

1. Abra **Controles → Configurar e testar…**, conecte e desconecte um controle. Confira os dispositivos detectados e as entradas na tela. Teste um direcional, um gatilho e a vibração em um controle compatível.
2. Escolha um console, jogador e perfil. Remapeie uma ação e um atalho. Ajuste os limiares, salve e reabra o diálogo. Confira se o perfil reaparece após desconectar e se outro console ou jogador mantém a própria configuração.
3. Abra um jogo e use o perfil do jogador 1. Confira o turbo e teste **F5/F7** para salvar e carregar o estado rápido, **F6/F9** para velocidade e rebobinagem, **P** para pausa, **F10** para o menu, **F11** para tela cheia e **F12** para a captura. Se remapeou algum atalho, use a nova entrada. [Mapeamentos e testes](ENTRADA.md)

## Como validar a etapa 4

1. Abra um jogo com som e segure **F6**. Alterne entre **2×**, **4×**, **8×** e **Sem limite** em **Emulação → Velocidade**. O som deve continuar com **Áudio no avanço rápido → Acelerado**. Alterne para **Mudo**, volte a **Acelerado** e confirme que o áudio também volta ao soltar F6.
2. Abra um cartucho de NES com multiplayer local. Em **Emulação → Multiplayer local → Atribuir controles…**, selecione um controle para cada jogador ou use as duas configurações de teclado. Confira que cada jogador movimenta somente seu personagem. [Teclas do jogador 2](ENTRADA.md)
3. No GBA ou GB/GBC, abra o primeiro cartucho e use **Emulação → Multiplayer local → Abrir segundo cartucho…**. Escolha um cartucho compatível do mesmo console. Os dois jogos começam juntos, em tela dividida. Em cada jogo, entre no modo que usa o cabo. **Resetar** reinicia os dois e **Encerrar cabo link** reabre o primeiro sozinho.

Durante o cabo link, a saída de som e o indicador de BIOS correspondem ao lado esquerdo. A rebobinagem e o estado rápido ficam indisponíveis porque os estados individuais dos núcleos carecem do estado do cabo. A compatibilidade com jogos comerciais, o cabo em Windows e a audição em hardware estão **não verificados**.

## Como validar a etapa 5

1. Abra duas instâncias do TouEmu e carregue a mesma ROM em ambas. No GBA ou GB/GBC, prepare os dois cartuchos pela opção de cabo link local, na mesma ordem.
2. Em uma janela, use **Emulação → Netplay experimental → Criar sala…**. Na outra, use **Entrar por IP…** com `127.0.0.1` e a porta escolhida. Confira o papel de cada jogador e o atraso no rodapé.
3. Teste entradas simultâneas. Para conferir a validação da sala, tente entrar com outra ROM. Use **Sair da sala** para retornar à sessão local. [Guia do multiplayer online](MULTIPLAYER.md)

Rollback fica pendente. Os testes verificaram cartuchos sintéticos em TCP local e interromperam a sessão quando o estado de um lado foi alterado de propósito. Determinismo com outros mapeadores, jogos comerciais, Internet pública e Windows continua **não verificado**.

## Como validar a etapa 6

1. Abra um jogo e use **Emulação → Estados salvos…** para gravar os slots 1 e 2 em momentos distintos. Feche o TouEmu, abra o mesmo jogo e confira as duas miniaturas. Carregue cada slot e compare a posição do jogo. Em **Preferências**, habilite **Estado automático**, jogue, feche a janela e reabra o jogo para conferir a retomada.
2. Em **Emulação → Códigos de trapaça…**, insira um código correspondente à revisão da sua ROM. Use um código por linha. Reabra o jogo e confira que o código permanece salvo. Coloque `#` no início da linha para desativá-lo. [Formatos aceitos](FORMATOS.md#códigos-de-trapaça)
3. Abra **Arquivo → Biblioteca…**, busque pelo nome ou console, marque um favorito e filtre por **Só favoritos**. Reabra o jogo pela biblioteca. Pause e feche a janela, depois confira o tempo registrado e o item em **Arquivo → Recentes**.
4. Em **Tela**, compare **Escala inteira**, **Proporção**, os cinco filtros e a **Paleta GB/GBC** em um jogo compatível. Para experimentar **Esticar**, desmarque **Escala inteira** e redimensione a janela. Entre e saia da tela cheia com **F11** ou seu atalho configurado.
5. Use **Tela → Capturar imagem…**, **Gravar vídeo…** e **Gravar áudio…**. Encerre cada gravação para abrir o arquivo resultante. O vídeo é AVI com quadros MJPEG, e a faixa de áudio fica em uma gravação WAV separada. [Captura e gravação](FORMATOS.md#captura-e-gravação)
6. Em **Preferências**, habilite **Pausar ao perder o foco** e mude para outra janela. Confira a pausa no rodapé ao voltar. Selecione **Idioma → English**, reabra o TouEmu e confira os menus e as opções persistidas.

## Como validar a etapa 7

1. Com a tela inicial aberta, passe o mouse por **Arquivo → BIOS** e **Tela → Filtro**. Confira se os nomes dos submenus, as opções selecionadas e as desativadas são legíveis. Em **Áudio → Volume**, confira também os números do controle.
2. Abra **Preferências → Temas por console…**. Escolha GBA, use **Editar cores…** para criar uma cópia e clique em **Aplicar**. Escolha um tema diferente para GB/GBC ou NES. Abra uma ROM de cada console e confira a troca de moldura e de cores.
3. Use **Exportar JSON…** e depois **Importar JSON…** com o arquivo salvo. Reabra o TouEmu para confirmar as escolhas e selecione **Retrô (padrão)** para voltar à aparência original. [Exemplo de JSON e campos aceitos](TEMAS.md)

## Como validar a etapa 8

1. Gere os instaladores desktop com `mvn -Pinstaller clean verify` em cada sistema e confira a versão exibida nas propriedades do pacote. [Instaladores](INSTALADORES.md)
2. Gere o APK com `./gradlew :app:assembleDebug` em `android/`, instale-o e abra cartuchos próprios dos três consoles. Exercite o seletor de ZIP, o áudio, os controles na tela e o controle físico. [Android](ANDROID.md)
3. Confira os três artefatos na execução de um push ou pull request. Depois, configure os Secrets e use uma tag `v*` para conferir a assinatura do APK e os três assets da Release. [GitHub Actions](GITHUB-ACTIONS.md)

## Como validar a Parte 1 · Rodapé da BIOS

O `mvn clean verify` passou no Linux com 37 testes. Em Xvfb, a janela do GBA exibiu o aviso de tamanho inválido, ocultou a linha e a dica ao aceitar o firmware sintético e voltou a exibir o aviso de inicialização direta quando o arquivo ficou ausente.

1. Em **Arquivo → BIOS**, selecione uma BIOS própria válida e abra uma ROM de GBA ou GB/GBC. Confira se a confirmação e o caminho desapareceram do rodapé.
2. Selecione um arquivo ausente ou inválido e repita. Confira se o aviso correspondente aparece. [Mensagens da BIOS](BIOS.md)

## Como validar a Parte 2 · APK de distribuição

Na verificação local, o Gradle concluiu `assembleRelease` e `assembleDebug`, com R8 e redução de recursos no release. Os quatro APKs release receberam a mesma assinatura de teste e passaram no `apksigner`. Os scripts do CI foram exercitados localmente com tag sem Secrets, push comum sem Secrets e tag com chave de teste. O Maven passou com 37 testes no Linux. A instalação em Android e a execução do workflow no GitHub permanecem **não verificadas** para esta parte.

1. Configure a assinatura local e rode `./gradlew :app:assembleRelease` em `android/`. Confira os três APKs por arquitetura e o universal em `app/build/outputs/apk/release/` e execute `apksigner verify` em cada um. Instale o universal ou a variante do aparelho e abra uma ROM própria para exercitar o JNI após a redução com R8. [Build e assinatura Android](ANDROID.md)
2. No GitHub, confira que um push comum sem Secrets gera somente o APK universal de debug no artefato Android. Em uma tag de distribuição, confira o único APK universal de release assinado junto com o `.deb` e o `.exe`. Uma tag sem os Secrets deve falhar no job Android. [GitHub Actions](GITHUB-ACTIONS.md)

## Inconsistências e pontos a confirmar

- **Histórico e layout Git.** A mensagem de `737ceb9` menciona correção da tela preta, `.gitignore` e workflow. Naquela revisão há `BlankVideo` nos três consoles, e os arquivos de configuração chegaram à raiz do projeto na etapa 8.
- **Arquivos rastreados.** O índice contém `BIOS/gba_bios.bin`, `BIOS/gba_bios.zip`, `BIOS/GBC Bios (gbc_bios.bin).zip` e `BIOS/SNES Bios.zip`. O Maven prepara os pacotes com o JAR da aplicação. A ausência desses arquivos no instalador é independente da presença deles no Git.

### Perguntas a confirmar

- **O GitHub remoto tem Actions habilitado, permissões de release e tags publicadas?** A validação local não consultou as configurações da conta ou do repositório remoto.
- **O build com Temurin 21 e a instalação do `.exe` passam em Windows?** Falta executar o fluxo do WiX e verificar os atalhos e o núcleo nativo no sistema de destino.
- **Quais dispositivos e títulos são compatíveis?** Falta testar gamepads físicos, áudio com dispositivos reais, outros títulos dos três consoles e as arquiteturas além do Linux x86-64.
