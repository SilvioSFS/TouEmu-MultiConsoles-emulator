# Teclado e gamepad

A tabela mostra os padrões do jogador 1 no desktop para GBA, GB/GBC e NES, conforme os botões disponíveis em cada console. Veja também os [controles de DS e N64](#controles-de-ds-e-n64). Para o celular, veja [controles no Android](ANDROID.md#nintendo-ds-e-nintendo-64-no-celular).

| Ação | Teclado padrão | Gamepad padrão | Controle genérico |
| --- | --- | --- | --- |
| Direções | Setas | Direcional | Direcional `hat 0` |
| A / B | Z / X | Botões sul / leste | Botões 0 / 1 |
| L / R | A / S | Ombros esquerdo / direito | Botões 4 / 5 |
| Start / Select | Enter / Backspace | Start / Back | Botões 7 / 6 |
| Turbo A / Turbo B | C / V | Botões oeste / norte | Configurável |
| Salvar / carregar estado rápido | F5 / F7 | Configurável | Configurável |
| Avanço rápido / rebobinar | F6 / F9 | R3 / L3 | Botões 10 / 9 |
| Capturar imagem | F12 | Configurável | Configurável |
| Pausar / retomar | P | Configurável | Configurável |
| Abrir / fechar menu | F10 | Configurável | Configurável |
| Tela cheia | F11 | Configurável | Configurável |
| Inverter telas do DS | Ctrl+Shift+I | — | — |
| Painel de desempenho (etapas/FPS) | F8 | — | — |
| Marcar cena problemática / Modo Desenvolvedor | Ctrl+Shift+M / Ctrl+Shift+D | — | — |

O menu **Tela → Dicas de controle** (ligado por padrão) exibe no rodapé um resumo contextual das teclas e controles do console aberto. Para Bluetooth, hot-plug, **GameSir Nova Lite (4 modos)**, 8BitDo, Xbox, PlayStation, Switch Pro, assistente **Mapear controle** e **Diagnóstico do controle**, consulte [CONTROLES-BLUETOOTH.md](CONTROLES-BLUETOOTH.md).

O SDL3 inclui um banco de mapeamentos para controles Xbox, PlayStation, Nintendo Switch Pro e outros modelos. Ele fornece uma interface comum de gamepad, leitura genérica quando o modelo não tem mapeamento e vibração em dispositivos compatíveis. A camada SDL do LWJGL inclui bibliotecas nativas para as plataformas desktop já listadas no POM. Os índices dos 15 botões padronizados do arquivo antigo foram preservados. [API de gamepad do SDL3](https://github.com/libsdl-org/SDL/blob/main/include/SDL3/SDL_gamepad.h) · [LWJGL 3.4.3](https://github.com/LWJGL/lwjgl3/releases/tag/3.4.3)

## Controles de DS e N64

Antes de abrir o jogo, vá a **Controles → Configurar e testar…** na janela principal. Em **Console**, escolha **NDS** ou **N64**. Confira o jogador e o perfil. Estes são os [padrões do jogador 1](../ui/src/main/java/org/emu/ui/InputBindings.java) sem personalizações.

| Ação | Teclado ou mouse | Gamepad padronizado |
| --- | --- | --- |
| Direcional, A/B e Start nos dois consoles | Setas, Z/X e Enter | Direcional, botões sul/leste e Start |
| DS · X/Y | D/F | Botões oeste/norte |
| DS · L/R e Select | A/S e Backspace | Ombros esquerdo/direito e Back |
| DS · toque | Clique ou arraste na tela sensível ao toque | Use o mouse |
| N64 · analógico (cima, esquerda, baixo, direita) | Setas ou W/A/S/D | Analógico esquerdo; o direcional também move o analógico |
| N64 · botões C (cima, esquerda, baixo, direita) | T/F/G/H | Analógico direito |
| N64 · L/R e Z | Q/E e Shift | Ombros esquerdo/direito e gatilho esquerdo |
| Turbo A/B nos dois consoles | C/V | No N64, botões oeste/norte. No DS, esses botões já acionam X/Y e o turbo precisa de outra atribuição |

**Toque no DS.** Na janela principal, use **Tela → Telas do DS**. A mira indica onde o mouse atua como caneta. Em **Vertical**, clique na tela de baixo. Em **Horizontal**, clique à direita. **Inverter telas** move a área sensível para cima ou para a esquerda. Em **Uma tela**, marque **Inverter telas** para exibir a tela sensível ao toque. As margens e a dobradiça da moldura ficam fora da área de toque.

**Analógico do N64.** As setas e o direcional do gamepad acionam tanto o D-pad quanto o analógico, usado por alguns menus. W/A/S/D continuam como alternativa. O analógico esquerdo usa zona morta inicial de 20% e gatilhos usam limiar de 35%; ajuste os valores em **Controles → Configurar e testar…** se houver deriva ou pouca sensibilidade. Em controles genéricos, confira as entradas detectadas e atribua os botões específicos pelo diálogo.

**Atalhos das prévias.** Para acessar a prévia, marque o modo desenvolvedor do DS ou do N64 em **Preferências** antes de abrir o jogo. Na janela principal, os dois consoles usam os atalhos configurados para pausa, velocidade, captura e tela cheia. Na prévia, o jogador 1 usa **P** para pausar ou retomar, **F12** para capturar um PNG e **F6** ou **R3** para dobrar o limite de passos por atualização enquanto mantém o botão pressionado. No N64 com entrada direta, o tempo disponível para execução também dobra. O avanço manual permanece em 256 passos. Os atalhos de estado rápido, rebobinagem, menu e tela cheia da janela principal não estão ligados às prévias.

Na janela principal do N64, escolha os dispositivos em **Emulação → Multiplayer local → Atribuir controles…**. Nas prévias, use **Sessão → Atribuir controles…**. O segundo DS usa o perfil 2. Para dividir o teclado, configure também X/Y do segundo DS ou as ações específicas do N64 dos jogadores adicionais. As portas 3 e 4 do N64 têm padrão para gamepad e começam sem teclas. [Configuração de portas e acessórios](MULTIPLAYER.md#multiplayer-local-experimental-de-ds-e-n64)

## Controles de Nintendo 3DS e GameCube (experimentais)

Em **Controles → Configurar e testar…**, escolha **N3DS** ou **GAMECUBE** para editar os perfis de teclado e gamepad (incluindo Bluetooth/USB via SDL3 e perfis por GUID).

| Ação | Teclado ou mouse | Gamepad padronizado |
| --- | --- | --- |
| 3DS · D-pad, A/B, X/Y, L/R, Start/Select | Setas, Z/X, D/F, A/S, Enter/Backspace | Direcional, sul/leste, oeste/norte, L1/R1, Start/Back |
| 3DS · Circle Pad, C-stick e ZL/ZR | Setas + T/F/G/H + Q | Analógico esquerdo (Circle Pad), analógico direito (C-stick), gatilhos L2/R2 (ZL/ZR) |
| 3DS · tela inferior sensível ao toque (`320×240`) | Clique ou arraste na tela inferior | Mouse no desktop ou toque direto no Android |
| 3DS · acelerômetro e giroscópio | Opcionais (ativados por `hid:USER`, gravidade padrão) | Leitura física em aparelho Android: **não verificado** |
| GameCube · 4 portas Joybus (`port(1)..port(4)`) | Jogadores 1 e 2 no teclado; portas 1–4 por gamepads em **Multiplayer local → Atribuir controles…** | Até 4 controles Bluetooth/USB independentes com reconexão estável (GUID+série), zona morta/limiar do perfil e vibração (`rumble`) |
| GameCube · A/B/X/Y, Start, Z e L/R | Z/X/C/V, Enter, Shift e Q/E | Sul/leste/oeste/norte, Start, L2/R1 (Z) e gatilhos analógicos L/R (`0..255`, clique digital em `>= 220`) |
| GameCube · analógico principal e C-stick | W/A/S/D e T/F/G/H | Analógico esquerdo e analógico direito |

No Android, `AndroidGamepadMapper` e `AndroidGamepadRegistry` entregam botões **X/Y** (DS/3DS/GameCube), **Z** (N64/GameCube), **analógico esquerdo**, **C-stick (analógico direito)** e **gatilhos analógicos normalizados (`-1`/`0`)** de `MainActivity.onGenericMotionEvent` até `GameSession`, incluindo os 4 modos do GameSir Nova Lite e o relatório de diagnóstico copiável. [Detalhes de controles Bluetooth e Android](CONTROLES-BLUETOOTH.md)

## Configurar e testar

1. Abra **Controles → Configurar e testar…** e selecione **Console**, **Jogador** e **Perfil**. **Todos** define o mapeamento comum aos consoles. **Mapeamento geral** inclui o teclado e define o padrão dos gamepads daquele escopo. Para personalizar um controle, selecione o nome detectado. Perfis gravados ficam disponíveis mesmo após desconectar o dispositivo.
2. Escolha uma célula de teclado, gamepad padrão ou controle genérico. Use **Remapear…** e pressione uma tecla, botão ou direcional. Para remapear um gatilho ou analógico, mova-o até ultrapassar o limiar exibido. **Esc** cancela a captura. **Desvincular** limpa a célula e **Restaurar padrões** reaplica os valores de fábrica ao escopo selecionado.
3. Ajuste **Zona morta** para os analógicos e **Limiar dos gatilhos** para os gatilhos padronizados. Nos dispositivos genéricos, um eixo que repousa perto de um extremo pode ser reconhecido como gatilho. Os limiares variam de 5% a 95%. Use **Entradas do controle** e as linhas destacadas para testar o sinal físico e seu mapeamento, inclusive com dispositivos conectados durante o diálogo.
4. Use **Testar vibração** para enviar um pulso curto aos controles compatíveis. Durante o jogo, o mGBA também encaminha a vibração de cartuchos compatíveis. O binjnes não fornece esse sinal.
5. Clique em **Salvar**, reabra o diálogo e confira o perfil. No NES e no cabo link de GBA ou GB/GBC, escolha os dispositivos em **Emulação → Multiplayer local → Atribuir controles…**. Cada jogador conserva seu teclado. Os dispositivos sem atribuição podem controlar o jogador 1 pela opção automática. A atribuição vale durante a sessão do aplicativo. Ao reconectar um gamepad, escolha-o novamente se tiver sido reconhecido como outro dispositivo.

Por padrão, o jogador 2 usa **I/J/K/L** para cima, esquerda, baixo e direita, **N/M** para A/B, **U/O** para L/R e **vírgula/ponto** para Start/Select. Os perfis 3 e 4 ficam disponíveis para edição e teste no diálogo.

Segure **Turbo A** ou **Turbo B** para repetir o botão aproximadamente 12 vezes por segundo. O botão normal continua disponível para manter a ação pressionada. Quando uma entrada tem uma ação comum do jogo e um atalho associados, a ação do jogo tem prioridade.

Em GBA, GB/GBC e NES, o estado rápido guarda um ponto em RAM para o cartucho atual. **Capturar imagem** grava um PNG do quadro em resolução nativa no caminho selecionado. Os menus **Emulação** e **Tela** também oferecem essas ações. O avanço e a rebobinagem desses consoles seguem as opções do [menu de velocidade](ESTADO-DO-PROJETO.md#como-validar-a-etapa-2).

## Perfis e persistência

Os perfis são gravados em `~/.emulador/controles.properties`. O TouEmu usa o identificador do modelo do SDL e inclui o número de série quando disponível. Controles iguais sem número de série compartilham o perfil. A configuração geral anterior continua sendo a base do jogador 1. O perfil de um controle tem precedência sobre o padrão daquela plataforma, e o perfil específico de console e controle tem precedência sobre o perfil do mesmo controle em **Todos**.

[Persistência](../ui/src/main/java/org/emu/ui/ControlSettings.java) · [Captura e teste](../ui/src/main/java/org/emu/ui/InputDialog.java) · [Detecção SDL3](../ui/src/main/java/org/emu/ui/GamepadBackend.java).
