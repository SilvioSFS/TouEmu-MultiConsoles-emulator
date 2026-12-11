# ROMs, ZIPs, estados e capturas

## Cartuchos aceitos

| Tipo | Extensões | Validação de cabeçalho |
| --- | --- | --- |
| GBA | `.gba` | Mínimo de `0xC0` bytes, byte fixo e checksum do cabeçalho |
| GB/GBC | `.gb`, `.gbc` | Mínimo de `0x150` bytes, checksum e tamanho mínimo calculado a partir do código de tamanho do cartucho |
| NES | `.nes` | Assinatura iNES/NES 2.0, PRG presente e tamanho suficiente para PRG, CHR e trainer opcional |

O carregador compara as extensões sem distinguir maiúsculas de minúsculas. A extensão escolhe o validador e o cabeçalho confirma se a entrada é aceita. Arquivos soltos têm limite de **128 MiB**. No NES, o binjnes verifica se o cartucho pode ser executado após a leitura do cabeçalho. Um mapeador incompatível ou tamanho NES 2.0 codificado por expoente gera uma mensagem ao abrir.

## Leitura do ZIP

1. O TouEmu abre o arquivo com `java.util.zip.ZipFile`. Lista arquivos com extensões compatíveis no interior da árvore de pastas. Entradas de diretório e outros formatos são ignorados. Caminhos completos duplicados de ROM são rejeitados.
2. Com uma entrada compatível, abre-a diretamente. Com várias, exibe **Escolher ROM do ZIP** com os caminhos internos. Cancelar preserva a sessão em uso. Com nenhuma, mostra `Nenhuma ROM compatível encontrada no arquivo .zip`.
3. Lê apenas os dados da entrada escolhida, em memória, com limite de **64 MiB descompactados por ROM**. Confere a quantidade de bytes e o CRC antes da validação do cabeçalho. A aplicação não extrai o conteúdo para a pasta do jogo.
4. Se o Java reportar ZIP inválido, CRC incorreto ou leitura incompleta da entrada, o diálogo e o rodapé exibem `Arquivo .zip corrompido ou protegido por senha.`. Essa mensagem também cobre formatos de criptografia rejeitados pelo Java. Caminhos duplicados, limite de tamanho excedido e cabeçalhos inválidos têm mensagens próprias. O cartucho anterior permanece aberto.

O rodapé mostra o nome do cartucho interno. A dica da linha de sessão contém o caminho do arquivo ZIP e o caminho interno. A biblioteca conserva os dois caminhos em `~/.emulador/library.properties` para reabrir a entrada escolhida. O SHA-256 dos bytes da ROM associa o jogo aos seus estados, códigos, favorito e tempo jogado, mesmo quando ele é aberto por outro nome ou caminho.

## Estados e save de bateria

**Emulação → Estados salvos…** usa `~/.emulador/games/<sha256-da-rom>/` e guarda os cinco slots em `slot1.state` a `slot5.state`. `auto.state` é o slot dedicado ao estado automático. Os arquivos incluem uma miniatura de 120 × 80, data, versão do TouEmu, plataforma e o estado do núcleo. O TouEmu confere esses dados e a integridade do estado antes de restaurá-lo. Já **F5/F7** salva ou carrega o estado rápido em memória. Estados ficam indisponíveis durante o cabo link e o netplay.

**Preferências → Estado automático** grava a cada 30 segundos durante a partida, na troca de jogo e ao fechar a janela. Ao abrir a mesma ROM, o TouEmu tenta restaurar o slot automático. A gravação independente do save de bateria `.sav` segue pendente. [Caminhos previstos para saves de bateria](../core/src/main/java/org/example/touemu/core/SaveStorage.java)

## Códigos de trapaça

Abra **Emulação → Códigos de trapaça…** para editar a lista. Digite um código por linha e use `#` no início de uma linha para desativar o código ou inserir uma anotação. A lista fica em `cheats.txt` no mesmo diretório dos estados da ROM. Códigos são aplicados a partidas locais com um cartucho.

| Console | Formato | Sintaxe |
| --- | --- | --- |
| NES | Game Genie | Seis ou oito letras do alfabeto `APZLGITYEOXUKSVN` |
| GBA | GameShark ou CodeBreaker | `XXXXXXXX XXXXXXXX` ou `XXXXXXXX XXXX`, respectivamente. O espaço é opcional |
| GB/GBC | GameShark ou CodeBreaker | `XXXXXXXX` ou `XXXXXX-XX`, respectivamente |

Cada `X` representa um dígito hexadecimal. Para aplicar um código, use a revisão da ROM à qual ele se destina. [Decodificação do Game Genie](https://tuxnes.sourceforge.net/gamegenie.html) · [Código-fonte do mGBA 0.10.5](https://github.com/mgba-emu/mgba/tree/0.10.5/src)

## Captura e gravação

| Menu **Tela** | Arquivo | Conteúdo |
| --- | --- | --- |
| Capturar imagem… | `.png` | Quadro na resolução nativa |
| Gravar vídeo… | `.avi` | Quadros MJPEG na resolução e taxa nativas, sem faixa de áudio |
| Gravar áudio… | `.wav` | PCM de 16 bits, na configuração de amostragem do núcleo, antes do volume do desktop |

Use **Encerrar gravação** antes de abrir o arquivo. A sessão aceita um tipo de gravação por vez, em jogo local. A gravação é finalizada ao atingir cerca de 1,9 GB. Os filtros, a moldura e a escala da janela são aplicados na apresentação da imagem.
