# Histórico do projeto

## Etapa 1 · Áudio e execução de NES

- Áudio de GBA e GB/GBC via mGBA, com controle dos quatro canais PSG e Direct Sound A/B no GBA e dos quatro canais no GB/GBC.
- CPU, PPU e APU de NES via binjnes, com controle dos dois pulsos, triângulo, ruído e DMC. O build busca apenas fontes do núcleo e licença na revisão fixada.
- Buffer circular PCM16, saída Java Sound em thread dedicada, ajustes graduais de ganho e sincronização pela cadência de quadros. O menu **Áudio** oferece volume, mudo, canais e 44.100 ou 48.000 Hz.
- Compilação Linux x86-64, sete testes automatizados e teste da janela com saída ALSA virtual. Audição em hardware, Windows e compatibilidade ampla de NES continuam pendentes. [Estado do projeto](ESTADO-DO-PROJETO.md)

## Histórico anterior à etapa 1

O levantamento original comparou `737ceb9` com a árvore de trabalho disponível na época. A ordem das mudanças dessa comparação não pode ser reconstruída pelo Git.

- **9 de dezembro de 2026 · `9bcd30c` · Initial commit.** Adiciona `.gitattributes`.
- **9 de dezembro de 2026 · `737ceb9` · feat: corrige BIOS, visual retrô, suporte a .zip e instaladores.** Introduz os cinco módulos, a interface, os carregadores, a configuração de empacotamento, o README, a licença e as capturas de tela. O título e o corpo do commit incluem itens que o conteúdo versionado não comprova. As diferenças estão descritas abaixo.
- **9 de dezembro de 2026 · `0e3199b` · docs: documenta arquitetura, BIOS, instaladores e histórico do projeto.** Registra o levantamento anterior à etapa de áudio.

## BIOS e boot ROM

- **Em `737ceb9`.** `BiosSettings` grava caminhos separados, e `BootRom` valida binários e ZIPs de firmware. A interface informa o resultado no rodapé. As classes GBA e GBC armazenam a BIOS e fornecem um framebuffer provisório.
- **Na árvore de trabalho.** A ponte do mGBA recebe os bytes da BIOS, executa o reset e oferece inicialização direta quando o firmware está ausente ou inválido. A janela distingue BIOS ausente, tamanho incorreto, ZIP inválido e conteúdo rejeitado.

## Tela preta e execução

- **Em `737ceb9`.** As classes de console retornam `BlankVideo`. O código do commit abre os cartuchos, mas a alegação de correção da tela preta na mensagem do commit não corresponde a um loop de CPU e vídeo nessa revisão.
- **Antes da etapa 1.** `MgbaConsole` e `mgba_bridge.c` ligaram GBA e GB/GBC ao loop de quadros. A janela passou a desenhar a imagem e medir FPS. O NES ainda entregava um framebuffer preto provisório, com taxa de quadros zero.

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
