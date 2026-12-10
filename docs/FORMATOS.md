# ROMs, ZIPs e caminhos de saves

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

O rodapé mostra o nome do cartucho interno. A dica da linha de sessão contém o caminho do arquivo ZIP e o caminho interno. Esses dados ficam no `RomImage` da sessão. A lista de jogos recentes ainda não foi implementada.

## Saves e save states

`SaveStorage.batteryPath(rom)` e `SaveStorage.statePath(rom, slot)` calculam caminhos em `~/.emulador/saves/`. A base do nome vem do arquivo do cartucho. Para ZIPs, o código usa o nome interno sem diretórios, remove a extensão e sanitiza caracteres proibidos. Por exemplo, `Pacote.zip → colecao/Jogo.gba` produziria `Jogo.sav` e `Jogo.state0` no diretório de saves. Cartuchos de mesmo nome podem receber o mesmo caminho.

A leitura e a gravação persistentes ainda não estão ligadas ao loop nem aos menus. Esses caminhos representam a convenção do código e a abertura da ROM não cria esses arquivos.

[Leitor e validadores](../core/src/main/java/org/example/touemu/core/RomLoader.java) · [Origem da imagem](../core/src/main/java/org/example/touemu/core/RomImage.java) · [Caminhos de saves](../core/src/main/java/org/example/touemu/core/SaveStorage.java).
