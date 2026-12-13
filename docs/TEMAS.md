# Temas por console

No desktop, abra **Preferências → Temas por console…**. Escolha **GBA**, **GB/GBC**, **NES**, **DS** ou **N64**, selecione um tema e clique em **Aplicar**. Ao carregar uma ROM, o TouEmu usa o tema do console detectado. A tela inicial usa o tema do último console aberto ou selecionado antes de abrir um jogo. **Retrô** recupera o visual original e continua como padrão no GBA, GB/GBC e NES.

As prévias experimentais têm dois temas incluídos no JAR, com logos e ícones próprios.

- [DS · Polar](../ui/src/main/resources/org/example/touemu/ui/themes/nds.json) usa uma moldura clara de portátil com uma dobradiça entre as telas. A separação acompanha os layouts vertical e horizontal, desaparece em tela única e fica fora da área de toque. O segundo DS local usa o mesmo tema.
- [N64 · Grafite](../ui/src/main/resources/org/example/touemu/ui/themes/n64.json) usa cinza e quatro portas decorativas em verde, azul, vermelho e amarelo. As cores das portas seguem `frame_accent`, `accent`, `button_edge` e `warning`, respectivamente.

O formato da moldura acompanha o console. A captura do jogo mantém a imagem original sem a moldura. Se já houver outro jogo aberto, fechar a prévia restaura os menus desse jogo.

**Editar cores…** cria uma cópia do tema selecionado. Escolha um nome, clique nas cores que deseja ajustar e salve a cópia. Use **Aplicar** para associá-la ao console. **Importar JSON…** adiciona um tema ao seletor. **Exportar JSON…** grava o tema selecionado em um arquivo que pode ser importado em outra instalação.

## Arquivo JSON

```json
{
  "name": "Cobre",
  "colors": {
    "panel": "#30251F",
    "ink": "#FFF1E4",
    "selection": "#705042",
    "frame": "#8C6248",
    "frame_light": "#B58561",
    "frame_accent": "#F7CAA0"
  }
}
```

`name` é obrigatório e aceita até 60 caracteres. `colors` é opcional. Cada cor usa o formato `#RRGGBB`, e os campos omitidos herdam as cores do tema retrô. O TouEmu ajusta a cor do texto quando a combinação com o fundo deixa a leitura difícil. [Referência de contraste](https://www.w3.org/WAI/WCAG22/Understanding/contrast-minimum.html)

| Chave em `colors` | Aplicação |
| --- | --- |
| `desk`, `shell`, `panel` | Fundo da janela, barra de menus, submenus e rodapé |
| `ink`, `muted`, `warning`, `accent` | Texto principal, texto secundário, avisos e destaques |
| `edge`, `line`, `selection` | Bordas, contornos e opção selecionada |
| `frame`, `frame_light`, `frame_accent`, `recess` | Moldura, brilho, detalhes e contorno da tela |
| `welcome`, `button_edge` | Fundo da tela inicial e borda do botão de abrir ROM |

Também é possível adicionar os campos abaixo na raiz do JSON. Os arquivos ficam incorporados em Base64 no tema exportado.

| Campo | Arquivo e limite |
| --- | --- |
| `fontTtf` | Fonte TrueType de até 1 MiB. A fonte padrão é Pixelify Sans |
| `logoPng` | Logo PNG de até 512 × 512 pixels e 1 MiB |
| `iconPng` | Ícone PNG da janela de até 256 × 256 pixels e 1 MiB |

O JSON tem limite de 5 MiB. O TouEmu valida o arquivo antes de adicionar o tema. Os temas importados e as cópias ficam em `~/.emulador/themes/`. A associação com cada console fica em `~/.emulador/desktop.properties`.
