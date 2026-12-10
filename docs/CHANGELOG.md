# Histórico do projeto

A consulta a `git log --all --name-status` na raiz do projeto Maven encontrou dois commits. As mudanças posteriores abaixo foram identificadas comparando `HEAD` com a árvore de trabalho. A ordem entre elas não pode ser reconstruída pelo Git.

- **9 de dezembro de 2026 · `9bcd30c` · Initial commit.** Adiciona `.gitattributes`.
- **9 de dezembro de 2026 · `737ceb9` · feat: corrige BIOS, visual retrô, suporte a .zip e instaladores.** Introduz os cinco módulos, a interface, os carregadores, a configuração de empacotamento, o README, a licença e as capturas de tela. O título e o corpo do commit incluem itens que o conteúdo versionado não comprova. As diferenças estão descritas abaixo.

## BIOS e boot ROM

- **Em `737ceb9`.** `BiosSettings` grava caminhos separados, e `BootRom` valida binários e ZIPs de firmware. A interface informa o resultado no rodapé. As classes GBA e GBC armazenam a BIOS e fornecem um framebuffer provisório.
- **Na árvore de trabalho.** A ponte do mGBA recebe os bytes da BIOS, executa o reset e oferece inicialização direta quando o firmware está ausente ou inválido. A janela distingue BIOS ausente, tamanho incorreto, ZIP inválido e conteúdo rejeitado.

## Tela preta e execução

- **Em `737ceb9`.** As classes de console retornam `BlankVideo`. O código do commit abre os cartuchos, mas a alegação de correção da tela preta na mensagem do commit não corresponde a um loop de CPU e vídeo nessa revisão.
- **Na árvore de trabalho.** `MgbaConsole` e `mgba_bridge.c` ligam GBA e GB/GBC ao loop de quadros. A janela desenha a imagem e mede FPS. O NES ainda entrega um framebuffer preto provisório, com taxa de quadros zero.

## Visual retrô e controles

- **Em `737ceb9`.** O projeto inclui tema, fonte Pixelify Sans, logo, molduras, menu de vídeo, ícones PNG e ICO e capturas de tela.
- **Na árvore de trabalho.** O nome do cartucho tem área própria no rodapé. O código de teclado e gamepad inclui mapeamento, configuração persistente, detecção por GLFW e diálogo de testes.

## ROMs em ZIP

- **Em `737ceb9`.** `RomLoader` e a janela listam entradas compatíveis, oferecem seleção quando há várias e leem a entrada escolhida em memória, com limite de 64 MiB. `RomImage` identifica o arquivo externo e a entrada. `SaveStorage` calcula nomes de arquivos.
- **Na árvore de trabalho.** Os núcleos GBA/GB/GBC consomem os mesmos bytes de uma ROM solta ou em ZIP. Gravação e leitura persistentes de saves e estados, assim como jogos recentes, seguem pendentes.

## Instaladores

- **Em `737ceb9`.** O POM e os arquivos de argumentos incluem o perfil `installer` para `.deb` e `.exe`, com ícones e runtime Java.
- **Na árvore de trabalho.** O build inclui a biblioteca nativa do mGBA. O `.deb` foi gerado e o lançador extraído testado no Linux. O `.exe` permanece a confirmar. Consulte [Estado do projeto](ESTADO-DO-PROJETO.md).

## Preparação para o GitHub

- **Em `737ceb9`.** A revisão inclui README, licença MIT e imagens em `docs/`. Inclui também quatro arquivos em `BIOS/` e 57 entradas em diretórios `target/`. A mensagem menciona `.gitignore` e workflow, mas a árvore Git do commit não contém esses arquivos.
- **No ambiente atual.** O `.gitignore` e o `release.yml` existem na pasta pai do repositório Maven. Um repositório separado na subpasta `TouEmu/` contém um commit inicial próprio (`8d8a5ca`) com `.gitattributes`, sem os módulos. As referências locais observadas na raiz Maven apontavam para `737ceb9` e não havia tags locais. A organização pretendida e a situação do GitHub remoto estão a confirmar. Consulte [GitHub Actions](GITHUB-ACTIONS.md).
