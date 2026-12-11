# Teclado e gamepad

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

O SDL3 inclui um banco de mapeamentos para controles Xbox, PlayStation, Nintendo Switch Pro e outros modelos. Ele fornece uma interface comum de gamepad, leitura genérica quando o modelo não tem mapeamento e vibração em dispositivos compatíveis. A camada SDL do LWJGL inclui bibliotecas nativas para as plataformas desktop já listadas no POM. Os índices dos 15 botões padronizados do arquivo antigo foram preservados. [API de gamepad do SDL3](https://github.com/libsdl-org/SDL/blob/main/include/SDL3/SDL_gamepad.h) · [LWJGL 3.4.3](https://github.com/LWJGL/lwjgl3/releases/tag/3.4.3)

## Configurar e testar

1. Abra **Controles → Configurar e testar…** e selecione **Console**, **Jogador** e **Perfil**. **Todos** define o mapeamento comum aos consoles. **Mapeamento geral** inclui o teclado e define o padrão dos gamepads daquele escopo. Para personalizar um controle, selecione o nome detectado. Perfis gravados ficam disponíveis mesmo após desconectar o dispositivo.
2. Escolha uma célula de teclado, gamepad padrão ou controle genérico. Use **Remapear…** e pressione uma tecla, botão ou direcional. Para remapear um gatilho ou analógico, mova-o até ultrapassar o limiar exibido. **Esc** cancela a captura. **Desvincular** limpa a célula e **Restaurar padrões** reaplica os valores de fábrica ao escopo selecionado.
3. Ajuste **Zona morta** para os analógicos e **Limiar dos gatilhos** para os gatilhos padronizados. Nos dispositivos genéricos, um eixo que repousa perto de um extremo pode ser reconhecido como gatilho. Os limiares variam de 5% a 95%. Use **Entradas do controle** e as linhas destacadas para testar o sinal físico e seu mapeamento, inclusive com dispositivos conectados durante o diálogo.
4. Use **Testar vibração** para enviar um pulso curto aos controles compatíveis. Durante o jogo, o mGBA também encaminha a vibração de cartuchos compatíveis. O binjnes não fornece esse sinal.
5. Clique em **Salvar**, reabra o diálogo e confira o perfil. No NES e no cabo link de GBA ou GB/GBC, escolha os dispositivos em **Emulação → Multiplayer local → Atribuir controles…**. Cada jogador conserva seu teclado. Os dispositivos sem atribuição podem controlar o jogador 1 pela opção automática. A atribuição vale durante a sessão do aplicativo. Ao reconectar um gamepad, escolha-o novamente se tiver sido reconhecido como outro dispositivo.

Por padrão, o jogador 2 usa **I/J/K/L** para cima, esquerda, baixo e direita, **N/M** para A/B, **U/O** para L/R e **vírgula/ponto** para Start/Select. Os perfis 3 e 4 ficam disponíveis para edição e teste no diálogo.

Segure **Turbo A** ou **Turbo B** para repetir o botão aproximadamente 12 vezes por segundo. O botão normal continua disponível para manter a ação pressionada. Quando uma entrada tem uma ação comum do jogo e um atalho associados, a ação do jogo tem prioridade.

O estado rápido guarda um ponto em RAM para o cartucho atual. **Capturar imagem** grava um PNG do quadro em resolução nativa no caminho selecionado. Os menus **Emulação** e **Tela** também oferecem essas ações. O avanço e a rebobinagem continuam sujeitos às opções do [menu de velocidade](ESTADO-DO-PROJETO.md#como-validar-a-etapa-2).

## Perfis e persistência

Os perfis são gravados em `~/.emulador/controles.properties`. O TouEmu usa o identificador do modelo do SDL e inclui o número de série quando disponível. Controles iguais sem número de série compartilham o perfil. A configuração geral anterior continua sendo a base do jogador 1. O perfil de um controle tem precedência sobre o padrão daquela plataforma, e o perfil específico de console e controle tem precedência sobre o perfil do mesmo controle em **Todos**.

[Persistência](../ui/src/main/java/org/example/touemu/ui/ControlSettings.java) · [Captura e teste](../ui/src/main/java/org/example/touemu/ui/InputDialog.java) · [Detecção SDL3](../ui/src/main/java/org/example/touemu/ui/GamepadBackend.java).
