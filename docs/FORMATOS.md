# ROMs, ZIPs, estados e capturas

## Cartuchos aceitos

| Tipo | Extensões | Validação de cabeçalho |
| --- | --- | --- |
| GBA | `.gba`, `.agb` | Mínimo de `0xC0` bytes, byte fixo e checksum do cabeçalho |
| GB/GBC | `.gb`, `.gbc`, `.dmg`, `.cgb`, `.sgb` | Mínimo de `0x150` bytes, checksum e tamanho mínimo calculado a partir do código de tamanho do cartucho |
| NES | `.nes`, `.ines` | Assinatura iNES/NES 2.0, PRG presente e tamanho suficiente para PRG, CHR e trainer opcional |
| DS | `.nds`, `.srl` | Mínimo de `0x160` bytes, CRC16 do cabeçalho e seções ARM9 e ARM7 não vazias dentro do arquivo |
| N64 | `.z64`, `.n64`, `.v64`, `.u64` | Mínimo de `0x1000` bytes, tamanho múltiplo de quatro e uma das quatro assinaturas abaixo |
| GameCube | `.iso`, `.gcm`, `.ciso`, `.gcz`, `.rvz`*, `.dol` (e `.nkit.iso`*) | Magic GameCube `0xC2339F3D` em `0x1C` (`.iso`/`.gcm`), contêiner `CISO`/`GCZ` (`0xB10BC001`, zlib), executável `.dol` (seções texto/dados válidas) ou detecção explícita de `.nkit.iso` (`"NKIT"` em `0x0200`) e `.rvz` (`"RVZ\x01"`) |
| 3DS | `.3ds`, `.cci`, `.cia`, `.cxi`, `.3dsx` | Assinatura `NCSD` em `0x100` (`.3ds`/`.cci`), `NCCH` em `0x100` (`.cxi`), cabeçalho `CIA` válido ou magic `"3DSX"` (homebrew devkitPro/ctrulib) |

*\* **Notas de formatos de disco do GameCube e 3DS:** imagens grandes (> 64 MiB) de GameCube e 3DS são lidas diretamente do disco via `AsyncDiscReader` (janelas `MappedByteBuffer` + prefetch), sem exigir carga integral na RAM. Em **`.nkit.iso`**, o TouEmu detecta a assinatura `"NKIT"`, lê pelos offsets reescritos e exibe aviso claro explicando que se trata de imagem reduzida sem o preenchimento original (recomendando `.iso`/`.gcm`/`.ciso`/`.gcz`). Para **`.rvz`**, o emulador detecta o formato e exibe mensagem clara pedindo `.iso`, `.gcm`, `.ciso` ou `.gcz` (leitura direta de blocos RVZ ainda não suportada).*

O carregador compara as extensões sem distinguir maiúsculas de minúsculas. A extensão escolhe o validador e o cabeçalho confirma se a entrada é aceita. Arquivos soltos têm limite de **128 MiB**. No NES, o binjnes verifica se o cartucho pode ser executado após a leitura do cabeçalho. Um mapeador incompatível ou tamanho NES 2.0 codificado por expoente gera uma mensagem ao abrir.

Em `.bin` e `.rom`, o carregador procura um cabeçalho válido de N64, NES, DS, GBA ou GB/GBC, nessa ordem. Para todas as extensões de cartucho, se a validação inicial falhar, tenta novamente após um prefixo de copiador de 512 bytes. O limite de tamanho inclui esse prefixo. A remoção ocorre apenas em memória e antes do cálculo do hash.

As extensões alternativas aceitam os mesmos dados de cartucho da tabela. Por exemplo, `.sgb` usa o núcleo de GB/GBC, sem emulação dos acessórios do Super Game Boy. Uma imagem de disco, um arquivo de BIOS ou um programa sem cabeçalho de cartucho não se torna executável ao mudar o nome.

### Cabeçalhos de DS e N64

No DS, o [RomLoader](../core/src/main/java/org/emu/core/RomLoader.java) compara o CRC dos bytes `0x000` a `0x15D` com o valor em `0x15E`. Os descritores em `0x20` e `0x30` indicam a localização e o tamanho das seções ARM9 e ARM7. Um erro de CRC ou de seção fora da ROM ocorre antes da execução. Após validar o cabeçalho, a [inicialização direta](BIOS.md#inicialização-direta-do-ds) identifica imagens já decifradas e usa a BIOS ARM7 local para áreas seguras cifradas. O campo `0x6C` contém o CRC16 da área segura original. As seções ainda precisam de destinos de memória implementados.

No N64, os quatro primeiros bytes do cartucho determinam a conversão, independentemente da extensão de N64 usada.

| Extensão habitual | Primeiros bytes | Conversão em memória |
| --- | --- | --- |
| `.z64` | `80 37 12 40` | Mantém a ordem original (big-endian) |
| `.v64` | `37 80 40 12` | Troca os bytes de cada par |
| `.n64` | `40 12 37 80` | Inverte os quatro bytes de cada palavra |
| Qualquer extensão de N64 ou binário genérico | `12 40 80 37` | Troca as duas metades de cada palavra de 32 bits |

A normalização ocorre antes do SHA-256 e preserva o arquivo original. Cópias do mesmo cartucho que diferem só na ordem dos bytes compartilham o save e a entrada na biblioteca. A biblioteca registra o caminho da última cópia aberta.

## Leitura do ZIP

1. O TouEmu abre o arquivo com `java.util.zip.ZipFile`. Lista arquivos com extensões compatíveis no interior da árvore de pastas. Em `.bin` e `.rom`, examina no máximo 4.608 bytes de cada entrada dentro do limite e ignora as que não têm cabeçalho reconhecido. Diretórios e outros formatos são ignorados. Caminhos completos duplicados de ROM são rejeitados.
2. Com uma entrada compatível, abre-a diretamente. Com várias, exibe **Escolher ROM do ZIP** com os caminhos internos. Cancelar preserva a sessão em uso. Com nenhuma, mostra `Nenhuma ROM compatível encontrada no arquivo .zip`.
3. Carrega por inteiro apenas a entrada escolhida, em memória, com limite de **128 MiB descompactados por ROM** (cobrindo inclusive cartuchos de Nintendo DS de até 128 MiB; imagens grandes de disco GameCube/3DS acima disso exibem orientação clara para abertura fora do ZIP). Confere a quantidade de bytes e o CRC antes de validar novamente e normalizar os dados. A aplicação não extrai o conteúdo para a pasta do jogo.
4. Se o Java reportar ZIP inválido, CRC incorreto ou leitura incompleta da entrada, o diálogo e o rodapé exibem `Arquivo .zip corrompido ou protegido por senha.`. Essa mensagem também cobre formatos de criptografia rejeitados pelo Java. Caminhos duplicados, limite de tamanho excedido e cabeçalhos inválidos têm mensagens próprias. O cartucho anterior permanece aberto.

No desktop, a biblioteca conserva o caminho do ZIP e o da entrada em `~/.emulador/library.properties`. O SHA-256 da ROM identifica o jogo mesmo quando ele é aberto por outro nome ou caminho. O limite de 128 MiB também se aplica ao arquivo selecionado no [Android](ANDROID.md#como-usar). O [segundo DS local na janela principal](MULTIPLAYER.md#nintendo-ds-sem-fio-local-simulado-na-janela-principal) aceita tanto `.nds` solto quanto `.zip`.

## Estados e save de bateria

O save de bateria guarda dados gravados pelo jogo. Um estado salvo registra a execução inteira e permite retomar aquele instante. Todos os sete consoles (**GBA, GB/GBC, NES, DS, N64, GameCube e 3DS**) oferecem estados salvos e rebobinagem no desktop; DS, N64, GameCube e 3DS também gravam saves de bateria / cartão de memória automaticamente.

### Saves de DS, N64, GameCube e 3DS

| Console | Caminho no desktop | Conteúdo de um arquivo de save do TouEmu |
| --- | --- | --- |
| DS | `~/.emulador/saves/NDS/<sha256>.sav` | EEPROM de 512 B, 8, 32 ou 64 KiB. Flash de 256, 512 KiB ou 1 MiB |
| N64 | `~/.emulador/saves/N64/<sha256>.sav` | EEPROM de 512 B ou 2 KiB, SRAM de 32 KiB ou FlashRAM de 128 KiB. Em seguida, quatro blocos de 32 KiB dos Controller Paks na ordem das portas |
| **GameCube** | `~/.emulador/saves/GAMECUBE/<sha256>.sav` (Slot A) e `<sha256>.slotb.raw` (Slot B) | Cartão de memória virtual oficial de 512 KiB (59 blocos livres) formatado automaticamente conforme **YAGCD §12.1–§12.3** (serial de 12 bytes, somas de verificação, Diretório/BAT com backup e `OSSramEx.flashID`); cartões legados em branco são reformatados automaticamente |
| **3DS** | `~/.emulador/saves/N3DS/<sha256>.sav` | `SaveData` dimensionado automaticamente pelos metadados do cartucho (`SaveDataSize` no ExHeader `0x1C0`, mídia `CARD1`/`CARD2`/`SD_VIRTUAL` — ex.: `1.024 KiB` em *Pokémon X*), criado automaticamente no tamanho correto quando ausente |

Na janela principal, DS e N64 carregam o arquivo ao abrir a ROM e gravam alterações a cada 30 segundos de execução, ao trocar de jogo e ao fechar. **Preferências → Memória de novos cartuchos do DS** permite indicar o tamanho antes de abrir a ROM. O modo automático estima 512 B para ROMs menores que 1 MiB e 64 KiB para as demais. O tamanho de um arquivo existente válido tem prioridade. Um save antigo de 512 B pode ser pequeno demais para o jogo. Faça uma cópia de segurança antes de movê-lo para testar outra capacidade.

A prévia carrega o arquivo ao abrir o cartucho principal e grava alterações ao fechar. Para fazê-lo manualmente, use **Sessão → Salvar dados do cartucho** ou **Carregar dados do cartucho**. O segundo DS conserva os dados só durante a sessão. No Android, o aplicativo usa o [armazenamento privado](ANDROID.md#nintendo-ds-e-nintendo-64-no-celular).

O [leitor de saves](../core/src/main/java/org/emu/core/ExperimentalConsole.java) rejeita tamanhos desconhecidos. Um arquivo de SRAM isolado não contém os blocos dos Controller Paks.

No N64, escolha **Preferências → Memória de novos cartuchos do N64** antes de abrir um jogo sem save. A seleção vale para novos arquivos até ser alterada. O padrão é SRAM e preserva o formato anterior de 160 KiB. Os demais totais são 131.584 bytes para EEPROM 4 Kbit, 133.120 para EEPROM 16 Kbit e 262.144 para FlashRAM. Um save válido define o tipo pelo tamanho em bytes e prevalece sobre o menu. Para testar outra capacidade, feche o jogo e guarde uma cópia do arquivo anterior fora da pasta de saves.

### Estados salvos no desktop (GBA, GB/GBC, NES, DS, N64, GameCube e 3DS)

**Emulação → Estados salvos…** usa `~/.emulador/games/<sha256-da-rom>/` e guarda os cinco slots em `slot1.state` a `slot5.state`. `auto.state` é o slot dedicado ao estado automático. Os arquivos incluem uma miniatura de 120 × 80, data, versão do TouEmu, plataforma e o estado do núcleo (em DS, N64, GameCube `TGCS` e 3DS `T3DS`, serializado com páginas esparsas de 4 KiB e CRC32). O TouEmu confere esses dados e a integridade do estado antes de restaurá-lo. Já **F5/F7** salva ou carrega o estado rápido em memória. Estados ficam indisponíveis durante o cabo link e o netplay.

**Preferências → Estado automático** grava a cada 30 segundos durante a partida, na troca de jogo e ao fechar a janela. Ao abrir a mesma ROM, o TouEmu tenta restaurar o slot automático. Em GBA, GB/GBC e NES, a gravação independente do save de bateria `.sav` segue pendente. [Caminhos previstos para saves de bateria](../core/src/main/java/org/emu/core/SaveStorage.java)

## Códigos de trapaça

No desktop, abra **Sessão → Trapaças…** nas prévias experimentais ou **Emulação → Códigos de trapaça…** na janela principal, para todos os sete consoles. Digite um código por linha e use `#` no início de uma linha para desativar o código ou inserir uma anotação. A lista fica em `~/.emulador/games/<sha256>/cheats.txt`.

| Console | Formato | Sintaxe |
| --- | --- | --- |
| NES | Game Genie | Seis ou oito letras do alfabeto `APZLGITYEOXUKSVN` |
| GBA | GameShark ou CodeBreaker | `XXXXXXXX XXXXXXXX` ou `XXXXXXXX XXXX`, respectivamente. O espaço é opcional |
| GB/GBC | GameShark ou CodeBreaker | `XXXXXXXX` ou `XXXXXX-XX`, respectivamente |
| DS | Action Replay | `XXXXXXXX XXXXXXXX` com escritas `0`/`1`/`2` (32/16/8 bits), ativadores condicionais `5`/`6`/`9`/`A` e terminadores `D0`/`D2` |
| N64 | GameShark | `XXXXXXXX XXXX` com escritas `80`/`A0` (8 bits), `81`/`A1` (16 bits) e ativadores condicionais `D0`..`D3` |
| **GameCube** | Gecko / Action Replay | `XXXXXXXX XXXXXXXX` com escritas `00`/`02`/`04` (8/16/32 bits em MEM1 `0x80000000..0x817FFFFF`), condicionais `20`/`22`/`24` e terminadores `E0`/`E2` |
| **3DS** | Gateway / Action Replay | `XXXXXXXX XXXXXXXX` com escritas `0`/`1`/`2` (32/16/8 bits em endereços mapeados) e condicionais/terminadores `D0`/`D2` |

O [interpretador de códigos](../ui/src/main/java/org/emu/ui/ExperimentalCheats.java) aplica escritas e blocos condicionais ao cartucho principal antes de cada quadro na janela principal (ou antes de cada lote na prévia). O endereço deve estar alinhado à largura da escrita e dentro das faixas válidas de RAM do console. Sequências avançadas com ponteiros encadeados ou ASM injetado ainda ficam de fora.

Cada `X` representa um dígito hexadecimal. Para aplicar um código, use a revisão da ROM à qual ele se destina. [Decodificação do Game Genie](https://tuxnes.sourceforge.net/gamegenie.html) · [Código-fonte do mGBA 0.10.5](https://github.com/mgba-emu/mgba/tree/0.10.5/src)

## Captura e gravação

No desktop, use **Captura** na janela experimental e **Tela** na janela principal. A prévia grava o cartucho principal. O DS usa a disposição escolhida, com 256 × 384, 512 × 192 ou 256 × 192 pixels. O N64 usa 320 × 240 ou 640 × 480 na janela principal e 320 × 240 na prévia. Trocar a resolução do N64 encerra a gravação. O 16:9 afeta somente a exibição. Mudar a disposição do DS ou a taxa de áudio encerra a gravação em andamento na prévia.

| Ação | Arquivo | Conteúdo |
| --- | --- | --- |
| Capturar imagem… | `.png` | Quadro na resolução nativa |
| Gravar vídeo… | `.avi` | Quadros MJPEG sem faixa de áudio. Nas prévias, o AVI usa a cadência nominal de uma atualização a cada 33 ms |
| Gravar áudio… | `.wav` | PCM de 16 bits, na configuração de amostragem do núcleo, antes do volume do desktop |

Use **Encerrar gravação** antes de abrir o arquivo. A sessão aceita um tipo de gravação por vez, em jogo local. A gravação é finalizada ao atingir cerca de 1,9 GB. Os filtros, a moldura e a escala da janela são aplicados na apresentação da imagem.
