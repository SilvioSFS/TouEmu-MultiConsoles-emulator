# Controles Bluetooth no TouEmu

Revisão do subsistema de entrada no desktop e no Android. Esta página reúne o levantamento
do que existe hoje, os problemas encontrados, o que foi corrigido nesta revisão e a tabela de
compatibilidade por modelo. O controle de teste de referência é o **GameSir Nova Lite**, que
tem quatro modos (DualShock 4, receptor/XInput, Switch Pro e Android).

## 1. Levantamento: como a entrada funciona hoje

### Biblioteca

- O desktop usa o **SDL3** por meio do LWJGL **3.4.3** (`ui/pom.xml`). O SDL traz um **banco de
  mapeamentos interno** para Xbox, PlayStation, Switch Pro e vários modelos; o TouEmu não mantém
  um banco próprio.
- O Android **não usa o SDL**: lê `InputDevice` e `MotionEvent` do próprio sistema.

### Arquivos e responsabilidades

| Arquivo | Papel |
| --- | --- |
| [GamepadBackend.java](../ui/src/main/java/org/emu/ui/GamepadBackend.java) | Abre os dispositivos pelo SDL, lê botões, eixos e hats e expõe o `Gamepad` para a interface |
| [InputController.java](../ui/src/main/java/org/emu/ui/InputController.java) | Consulta o backend em um `Timer` do Swing, resolve perfis e envia os botões a cada porta `Input` |
| [ControlSettings.java](../ui/src/main/java/org/emu/ui/ControlSettings.java) | Lê e grava `~/.emulador/controles.properties` (perfis por console, jogador e dispositivo) |
| [InputBindings.java](../ui/src/main/java/org/emu/ui/InputBindings.java) | Mapeia ações (`ControlAction`) para teclas e controles de gamepad, com padrões e zona morta por analógico |
| [PadControl.java](../ui/src/main/java/org/emu/ui/PadControl.java) | Representa botão, eixo (positivo/negativo) ou direção de hat |
| [InputDialog.java](../ui/src/main/java/org/emu/ui/InputDialog.java) | Diálogo **Controles → Configurar e testar…**: remapeamento, zona morta e teste de vibração |
| [ExperimentalControls.java](../ui/src/main/java/org/emu/ui/ExperimentalControls.java) | Entrada das prévias de DS e N64, com portas por jogador |
| [MainActivity.java](../android/app/src/main/java/org/emu/android/MainActivity.java) | Entrada do Android: `dispatchKeyEvent` e `onGenericMotionEvent` |

### Detecção e abertura

1. `InputController` inicia um `Timer` do Swing de 16 ms que chama `GamepadBackend.poll()`.
2. `poll()` chama `SDL_UpdateJoysticks()` e `SDL_GetJoysticks()` e, para cada id, abre o
   dispositivo: `SDL_OpenGamepad` quando `SDL_IsGamepad` reconhece o modelo e `SDL_OpenJoystick`
   caso contrário.
3. A identidade do dispositivo (`ControlSettings.Device.key`) é o **GUID** de 32 caracteres
   hexadecimais, acrescido do número de série em Base64 quando o controle o informa.
4. Um controle reconhecido é **padronizado** (`standardized`): os índices seguem o layout do SDL
   (sul/leste/oeste/norte, ombros, D-pad como botões, gatilhos como eixos 4 e 5). Um controle não
   reconhecido usa o caminho **genérico**: botões brutos, hats e eixos por índice.

### Mapeamento

- Os perfis são resolvidos por precedência em `ControlSettings.bindings`: padrão de fábrica →
  global do jogador → global do console → global do dispositivo → console + dispositivo.
- O jogador 1 tem a configuração geral (`All`) como base; um perfil de dispositivo tem
  precedência sobre o padrão da plataforma.
- Gatilhos: no caminho padronizado usam o limiar de gatilho (`triggerThreshold`); no genérico, um
  eixo que repousa perto de um extremo é tratado como gatilho com base em
  `SDL_GetJoystickAxisInitialState`.

### Hot-plug, perfis e atribuição

- A lista de controles é atualizada a cada `poll()`; o perfil de cada dispositivo fica salvo por
  GUID (e série), então sobrevive a desconexões.
- A atribuição de jogador 1/2 (NES, GBA, GB/GBC) e das quatro portas de DS/N64 é feita em um
  diálogo e guarda o **id de instância** do SDL.

### Latência, vibração e bateria

- O `poll()` roda em um `Timer` de 16 ms na thread de eventos do Swing (EDT), a mesma que pinta a
  janela.
- A vibração é enviada por `SDL_RumbleJoystick` com potência fixa (`0x5000`/`0x6000`).
- Não há leitura de nível de bateria.

## 2. Problemas encontrados

1. **Identidade instável na atribuição de jogador.** A atribuição guarda o *id de instância* do
   SDL, que muda a cada reconexão. O controle que dorme e volta pode cair em outro jogador ou
   aparecer como "desconectado" até o usuário reatribuir.
2. **Controles duplicados.** O mesmo controle pode aparecer por USB e por Bluetooth como dois
   dispositivos na lista, sem deduplicação.
3. **Sem tipo normalizado.** A interface não informa se o controle foi reconhecido como Xbox,
   PlayStation, Switch ou genérico — é difícil saber em qual modo o Nova Lite está.
4. **Sem tela de diagnóstico.** Não há como ver nome, GUID, tipo, conexão, botões, eixos e hats em
   tempo real, nem copiar um relatório para relatar problemas.
5. **Sem assistente de mapeamento.** Um controle genérico sem mapeamento conhecido não abre
   nenhum fluxo guiado; o usuário precisa adivinhar os índices.
6. **Latência pelo EDT.** O `poll()` disputa a thread de interface; em cenas pesadas o atraso
   cresce.
7. **Vibração sem controle de intensidade.** A potência é fixa e não há ajuste no emulador.
8. **Sem nível de bateria.** Não há leitura quando o controle e o SDL suportam.
9. **Sem sobrescrita por GUID.** Não há como corrigir o mapeamento de um modelo específico sem
   alterar o código.
10. **Android parcial.** O gatilho analógico R2 nunca era lido e o L2 só era lido no N64 (virando
    Z); nos demais consoles os dois gatilhos não faziam nada. O D-pad funciona, mas por dois
    caminhos separados (botões `KEYCODE_DPAD_*` e eixo `AXIS_HAT_*`).
11. **Zona morta única.** Havia um só valor de zona morta para os dois analógicos; um controle com
    deriva em apenas um stick exigia comprometer a sensibilidade do outro.

## 3. O que foi corrigido nesta revisão

Cada correção abaixo corresponde a um problema da seção anterior. O que não pôde ser confirmado
em hardware aparece como **não verificado** na [tabela de compatibilidade](#4-tabela-de-compatibilidade).

1. **Identidade estável.** A atribuição de jogador passou a guardar a **chave do dispositivo**
   (GUID + série) em vez do id de instância do SDL, tanto no `InputController`
   (`firstKey`/`secondKey`) quanto no diálogo **Multiplayer local** (`ExperimentalControls`) e na
   escolha das quatro portas. O controle que dorme e reconecta volta ao mesmo jogador sem
   reiniciar o emulador.
2. **Sem duplicados nem fantasmas.** `GamepadBackend.deduplicate(...)` unifica controles
   com o mesmo número de série mesmo quando USB e Bluetooth têm GUIDs com prefixo de barramento
   diferente (`0300` vs. `0500`), mantendo a conexão com fio. Quando não há número de série, dois
   controles iguais no mesmo barramento são preservados (sem perder o jogador 2), enquanto um par
   USB + Bluetooth com a mesma assinatura de hardware (VID:PID do GUID ou nome) mantém a entrada
   com fio. Controles desconectados ou com estado `SDL_JOYSTICK_CONNECTION_INVALID` são removidos
   e fechados imediatamente para evitar fantasmas na lista.
3. **Tipo normalizado, VID:PID e modos do GameSir Nova Lite / 8BitDo.** Cada controle recebe um
   `Model` (`XBOX`, `PLAYSTATION`, `SWITCH`, `GENERIC`) a partir de `SDL_GetGamepadType`, `VID` do
   GUID SDL (`054C` Sony, `057E` Nintendo, `045E` Microsoft, `3537` GameSir, `2DC8` 8BitDo) e
   fallback pelo nome (inclusive quando cai em joystick bruto), além de `GamepadBackend.modeHint(...)`
   para distinguir claramente os **4 modos do GameSir Nova Lite** (DS4 Bluetooth → `PLAYSTATION`,
   receptor 2,4 GHz/USB XInput → `XBOX`, Switch Pro Bluetooth → `SWITCH`, Android HID Bluetooth →
   `GENERIC` sem reclassificar indevidamente como Xbox). A interface mostra o tipo detectado ao lado
   do nome.
4. **Tela de diagnóstico completa.** Item **Controles → Diagnóstico do controle…**
   ([GamepadDiagnostics.java](../ui/src/main/java/org/emu/ui/GamepadDiagnostics.java)):
   nome, tipo detectado, **Modo / Dica**, conexão, **Instância SDL**, **VID:PID**, GUID, chave do
   perfil, **Jogador atribuído**, **Perfil ativo** (Padrão vs. Personalizado), mapeamento (padrão/bruto),
   vibração, bateria, botões, direcional e eixos em tempo real, com **Copiar relatório** e tradução PT/EN.
5. **Assistente de mapeamento corrigido (`MappingWizard`).** Item **Controles → Mapear controle…**
   ([MappingWizard.java](../ui/src/main/java/org/emu/ui/MappingWizard.java)): captura por borda
   (`EdgeDetector`, impedindo que segurar um botão por >25 ms avance várias etapas em cascata),
   atualização contínua de hot-plug com o assistente aberto e inclusão de **X**, **Y** e **Z**
   (puláveis) para mapear controles genéricos / modo Android nos 7 consoles. Um controle **genérico
   sem mapeamento conhecido** abre o assistente sozinho (uma vez por dispositivo).
6. **Latência, gatilhos brutos e atribuição estável em 3DS e GameCube (4 portas).** O `poll()` roda
   em thread própria (`TouEmu controles`, 4 ms) com detecção de gatilhos brutos em repouso em `-1`
   ou `+1` mesmo quando o driver BlueZ omite `SDL_GetJoystickAxisInitialState` (travando o repouso na
   primeira amostra), publica a lista em campo `volatile` e `EmulationLoop` chama
   `InputController.deliverBeforeFrame()` imediatamente antes de cada quadro. **3DS** e **GameCube**
   (4 portas independentes em **Multiplayer local → Atribuir controles…**) agora respeitam a chave
   estável GUID+série, zona morta esquerda/direita e limiar de gatilho do perfil do controle.
7. **Intensidade da vibração.** Nova opção global em **Controles → Configurar e testar…**
   (0–100%; 100 mantém a intensidade do próprio controle e 0 desliga). O valor é aplicado em
   `InputController.scaled(...)`.
8. **Nível de bateria.** Lido por `SDL_GetJoystickPowerInfo` e mostrado no diagnóstico e na lista
   de dispositivos, quando a biblioteca e o controle informam.
9. **Sobrescrita por GUID.** O arquivo `~/.emulador/controles-sdl.txt` é carregado no início e
   passado ao SDL com `SDL_AddGamepadMapping`, permitindo corrigir o mapeamento de um modelo
   específico sem alterar o código. Veja a [seção 6](#6-sobrescrita-de-mapeamento-por-guid).
10. **Android (`InputDevice` e `MotionEvent`).** [AndroidGamepadMapper.java](../android/app/src/main/java/org/emu/android/AndroidGamepadMapper.java)
    e [AndroidGamepadRegistry.java](../android/app/src/main/java/org/emu/android/AndroidGamepadRegistry.java)
    (compilados e verificados em JVM Java 17) normalizam `AXIS_LTRIGGER`/`AXIS_BRAKE` e
    `AXIS_RTRIGGER`/`AXIS_GAS` pelo intervalo do `InputDevice` (cobrindo repouso em `-1` ou `0`),
    entregam analógico esquerdo, **C-stick (analógico direito)** e **gatilhos analógicos** reais
    tanto ao **N64** quanto ao **GameCube** (4 portas) e **3DS** (Circle Pad + C-stick + ZL/ZR)
    via `MainActivity` e `GameSession`, mantêm o D-pad por `KEYCODE_DPAD_*` e `AXIS_HAT_*` e
    incluem **Modo / Dica** e **Instância ID** no relatório de diagnóstico copiável.
11. **Zona morta por analógico.** `InputBindings` passou a guardar **zona morta esquerda e direita**
    separadas (`deadZoneLeft`/`deadZoneRight`); `deadZoneFor(eixo)` aplica a esquerda aos eixos 0/1
    e a direita aos eixos 2/3. Os perfis salvos com a chave antiga `deadZone` continuam válidos (ela
    passa a valer para os dois lados). Na tela **Configurar e testar…** há um valor para cada
    analógico.
12. **Hot-plug com o emulador aberto.** `GamepadBackend.poll()` passou a chamar `SDL_PumpEvents()`
    antes de `SDL_UpdateJoysticks()`. Sem essa chamada o SDL só listava os controles presentes
    quando o emulador abriu; um controle conectado com o emulador já aberto só era reconhecido
    reiniciando. Foi o sintoma relatado com o receptor USB do GameSir. Verificado no Linux com um
    gamepad virtual em `/dev/uinput` e com a classe real `GamepadBackend`.

## 4. Tabela de compatibilidade

Estados possíveis: **testado** (confirmado pelo usuário no próprio hardware) ou **não
verificado** (implementado, sem confirmação em hardware real).

| Modelo e modo | Reconhecido como | Estado |
| --- | --- | --- |
| Xbox One / Series (USB) | Xbox | não verificado |
| Xbox One / Series (Bluetooth) | Xbox | não verificado |
| DualShock 4 (USB / Bluetooth) | PlayStation | não verificado |
| DualSense (USB / Bluetooth) | PlayStation | não verificado |
| Nintendo Switch Pro Controller | Switch | não verificado |
| 8BitDo (XInput / DInput / Switch) | Xbox / Switch / Genérico | não verificado |
| Gamepad genérico (USB / Bluetooth) | Genérico (mapeado ou sem mapeamento) | não verificado |
| GameSir Nova Lite (DS4 — Bluetooth, Home+B / LED azul) | DualShock 4 / PlayStation (`054C:09CC` / `Wireless Controller`) | não verificado |
| GameSir Nova Lite (receptor 2,4 GHz / USB XInput — LED verde) | Xbox / XInput (`045E:*` ou `3537:*` USB) | não verificado |
| GameSir Nova Lite (Switch Pro — Bluetooth, Home+Y / LED vermelho) | Pro Controller / Switch (`057E:2009`) | não verificado |
| GameSir Nova Lite (Android / HID — Bluetooth, Home+A / LED amarelo) | Genérico (`3537:*` BT — assistente *Mapear controle* ou perfil salvo) | não verificado |
| Controle virtual SDL (teste) | Genérico/padronizado | testado (testes automatizados) |
| Android com controle Bluetooth (Xbox / PlayStation / Switch / Nova Lite / Genérico) | Mapeamento `InputDevice`/`MotionEvent` | não verificado |

## 5. Como testar

1. Ligue o Nova Lite no modo desejado (DS4, receptor/XInput, Switch ou Android) e conecte por USB
   ou Bluetooth. Abra o emulador.
2. Vá em **Controles → Diagnóstico do controle…** e confira **Nome**, **Tipo detectado** e
   **Conexão**. Compare com o modo escolhido no controle (o Nova Lite deve aparecer como
   PlayStation no modo DS4, Xbox no modo receptor e Switch no modo Switch).
3. Com um jogo aberto, teste **A/B/X/Y**, o **D-pad**, os **gatilhos** (LT/RT) e os **analógicos**.
   Confirme que A/B do GBA/NES ficam nas posições esperadas.
4. Em **Controles → Configurar e testar…**, ajuste a **zona morta esquerda** e a **direita**, o
   **limiar de gatilho** e a **intensidade da vibração** e use o teste de vibração.
5. Se o controle aparecer como **Genérico (sem mapeamento)**, o assistente **Mapear controle**
   abre sozinho; siga as etapas e salve o perfil. Para abrir manualmente, use
   **Controles → Mapear controle…**.
6. **Reconexão:** deixe o controle dormir/desligar durante o jogo e ligue de novo. Ele deve voltar
   ao mesmo jogador. Se não voltar, copie o relatório do diagnóstico e reporte.
7. **Multiplayer local:** em **Emulação → Multiplayer local**, reatribua jogadores pela interface e
   reconecte um controle para confirmar que ele mantém a mesma porta.

## 6. Sobrescrita de mapeamento por GUID

O SDL já traz um banco de mapeamentos para Xbox, PlayStation, Switch Pro e vários modelos. Quando
um controle tem um mapeamento incorreto, crie o arquivo `~/.emulador/controles-sdl.txt`, com uma
linha no formato do SDL por controle (linhas iniciadas por `#` são ignoradas):

```
03000000de280000fc11000001000000,Nova Lite,a:b0,b:b1,x:b2,y:b3,back:b6,start:b7,leftshoulder:b4,rightshoulder:b5,lefttrigger:a4,righttrigger:a5,dpup:b11,dpdown:b13,dpleft:b14,dpright:b12,
```

O GUID de 32 caracteres hexadecimais aparece no campo **GUID** da tela de diagnóstico. As letras e
os índices seguem o padrão de mapeamento do SDL (`a:bN` para botão, `a4` para eixo positivo). As
linhas válidas são enviadas ao SDL no início do emulador com `SDL_AddGamepadMapping`; um arquivo
sem linhas válidas ou ilegível é ignorado sem impedir a inicialização.
