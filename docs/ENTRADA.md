# Teclado e gamepad

| Ação | Teclado padrão | Gamepad padrão (GLFW) | Controle genérico |
| --- | --- | --- | --- |
| Cima | Seta para cima | Direcional para cima (11) | Direcional `hat 0` para cima |
| Baixo | Seta para baixo | Direcional para baixo (13) | Direcional `hat 0` para baixo |
| Esquerda | Seta para a esquerda | Direcional para a esquerda (14) | Direcional `hat 0` para a esquerda |
| Direita | Seta para a direita | Direcional para a direita (12) | Direcional `hat 0` para a direita |
| A | Z | A (0) | Botão 0 |
| B | X | B (1) | Botão 1 |
| L | A | Ombro esquerdo (4) | Botão 4 |
| R | S | Ombro direito (5) | Botão 5 |
| Start | Enter | Start (7) | Botão 7 |
| Select | Backspace | Back (6) | Botão 6 |

Os números são índices a partir de zero em `InputBindings`. Em um controle genérico, a disposição física depende do dispositivo. Os botões L/R são ações de GBA. O módulo NES recebe o estado da entrada na interface, com emulação do cartucho ainda pendente.

## Reconfigurar e testar

1. Abra **Controles → Configurar e testar…**. A janela lista os controles detectados e mostra as ações no campo **Pressionados**. O teste também funciona a partir da tela inicial.
2. Escolha uma ação e a coluna **Teclado**, **Gamepad padrão** ou **Controle genérico**. Use **Remapear…** e pressione uma tecla, mova um eixo ou acione um botão. O direcional do tipo `hat` está disponível na coluna de controle genérico. `Esc` cancela a captura.
3. Use **Desvincular** para limpar uma célula, **Restaurar padrões** para preencher o rascunho com o mapeamento inicial, **Salvar** para aplicar e gravar, ou **Cancelar** para descartar o rascunho.
4. Teste com a janela principal em foco, com o cartucho aberto e a emulação ativa. A pausa, um menu aberto ou a perda de foco suspendem a entrega de ações ao console.

O `GamepadBackend` consulta o GLFW durante a sessão, distingue gamepads com mapeamento padrão de joysticks genéricos e repassa falhas de inicialização ao diálogo. O mesmo mapeamento da categoria vale para os dispositivos daquela categoria. A compatibilidade com dispositivos físicos específicos está a confirmar.

## Arquivo de configuração

O caminho é `~/.emulador/controles.properties`, a partir da propriedade Java `user.home`. O teclado usa códigos de tecla do AWT. Os controles recebem um tipo e um índice. `none` representa uma ação desvinculada. Se o arquivo estiver ausente, a interface usa os padrões.

```properties
keyboard.A=90
gamepad.standard.A=button:0
gamepad.raw.UP=hat_up:0
gamepad.raw.SELECT=none
```

[Mapeamento e persistência](../ui/src/main/java/org/example/touemu/ui/InputBindings.java) · [Captura e teste](../ui/src/main/java/org/example/touemu/ui/InputDialog.java) · [Leitura de dispositivos](../ui/src/main/java/org/example/touemu/ui/GamepadBackend.java).
