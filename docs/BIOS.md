# BIOS, chaves e boot ROM

> **Regra de segurança e repositório:** o arquivo `.gitignore` bloqueia `/BIOS/`, `BIOS/**`, `/Vulkan/`, chaves e firmwares (`aes_keys.txt`, `boot9.bin`, `boot11.bin`, `seeddb.bin`, `shared_font.bin`, `dspfirm.cdc`, `dsp_rom.bin`, `dsp_coef.bin`), instaladores de SDK Vulkan (`vulkansdk-*.tar.xz`, `VulkanSDK-*.exe`), `.torrent` e todas as extensões de ROMs/discos (incluindo `.3ds`, `.cci`, `.cia`, `.cxi`, `.3dsx`, `.iso`, `.gcm`, `.ciso`, `.gcz`, `.rvz`). O `.gitattributes` também exclui `/BIOS` e esses formatos dos pacotes de código-fonte. **Nenhuma BIOS, chave, ROM ou SDK Vulkan entra nos instaladores `.deb`, `.exe` ou `.apk`.**

## Inventário atual da pasta `BIOS/` local

Levantamento dos arquivos presentes na pasta `BIOS/` da máquina de desenvolvimento (mantidos fora do Git e dos instaladores):

| Arquivo encontrado em `BIOS/` | Tamanho | Console | Mapeamento e situação |
| --- | ---: | --- | --- |
| `gba_bios.bin` | 16.384 B | GBA | BIOS solta válida (16 KiB) |
| `gba_bios.zip` | 13.660 B | GBA | Pacote ZIP com `gba_bios.bin` (preferido sobre o solto) |
| `GBC Bios (gbc_bios.bin).zip` | 2.151 B | GB/GBC | Pacote ZIP com `gbc_bios.bin` (2.304 B) |
| `Nintendo DS Bios and Firmware.zip` (ou arquivos soltos) | — | Nintendo DS | Pacote ZIP com `bios7.bin`/`biosnds7.rom` (16 KiB), `bios9.bin`/`biosnds9.rom` (4 KiB) e `firmware.bin` (256 KiB) lidos em memória via `java.util.zip` do JDK *(se houver `.rar` legado, extraia os 3 arquivos ou compacte em `.zip`)* |
| `GCN_BIOS.zip` | 5.479.047 B | **GameCube** | **Aceito diretamente em memória:** contém `USA/IPL.bin` (2 MiB), `EUR/IPL.bin` (2 MiB) e `JAP/IPL.bin` (2 MiB) |
| `dsp_rom.bin` / `dsp_coef.bin` | 8.192 B / 4.096 B | **GameCube** | **Aceitos (opcionais):** validados por `GameCubeFirmware` para futuro DSP LLE (áudio atual usa DSP HLE AX + JAudio) |
| `3ds.zip` | 63.508 B | **Nintendo 3DS** | **Aceito diretamente em memória:** contém `boot9.bin` (64 KiB · retail verificado; extrai automaticamente os 20 slots KeyX `0x2C..0x3F`) e `boot11.bin` (64 KiB · retail verificado) |
| `aes_keys.txt` | Texto | **Nintendo 3DS** | **Aceito (61 slots, `generator=sim`, 0 avisos):** suporta `generator` / `generatorConstant` e seções `:AES`/`:RSA`/`:ECC` para decifragem AES-128-CTR de NCCH, ExeFS e RomFS |
| `CTRPF-SP.zip` (`shared_font.bin`) | 3.348.280 B (descomp.) | **Nintendo 3DS** | **Aceito diretamente em memória:** `shared_font.bin` real (3.269 KiB, cabeçalho `CFNU` válido) lido direto do `.zip` sem extrair; renderiza os textos reais do sistema e dos jogos (com fallback CFNT embutido quando ausente) |
| `Z64 BIOS.7z` | 2.285.529 B | N64 (não aplicável) | Firmware do acessório Mr. Backup Z64 — não serve como `pif.rom` (N64 usa boot HLE) |
| `SNES Bios.zip` | 214.916 B | SNES (futuro) | Não utilizado pelos consoles atuais |
| `5422_20240206_archive.torrent` | 1.816 B | — | Arquivo `.torrent` ignorado pelo carregador |

Use o **Assistente de BIOS e chaves** no desktop (**Arquivo → BIOS → Assistente de BIOS e chaves…**) ou no Android (**Menu → Arquivo → BIOS e Firmware → Ver relatório de BIOS / Firmware…**) para inspecionar todos os consoles, os arquivos encontrados, os tamanhos validados e mensagens em português sobre o que falta ou está inválido. Na **primeira execução** de um console que precisa de BIOS/chaves (DS, GameCube ou 3DS) com arquivos ausentes ou inválidos, o assistente abre automaticamente mostrando a pasta esperada, a lista de arquivos necessários/encontrados e o botão **Selecionar pasta da BIOS…** (com opção *Não mostrar novamente para este console*); no rodapé da janela, avisos de BIOS ausente ou inválida também trazem o botão direto **Selecionar pasta da BIOS…** e nenhuma mensagem de sucesso `"BIOS carregada"` é exibida quando tudo já está pronto.

## Nintendo 3DS e Nintendo GameCube (experimentais)

| Console | Arquivo / pacote aceito (nomes comuns) | Tamanho esperado | Observação |
| --- | --- | ---: | --- |
| **Nintendo 3DS** | `aes_keys.txt`, `keys.txt`, `3ds_aes_keys.txt` (solto ou em `.zip`) | Texto (`key=hex32`) | Obrigatório apenas para cartuchos/CIAs cifrados: fornece `generator`/`generatorConstant` (KeyScrambler de hardware) e chaves 7.x/9.x (`slot0x25KeyX`, `slot0x18KeyX`, `slot0x1BKeyX`); combina-se automaticamente com os slots `0x2C..0x3F` extraídos do `boot9.bin` |
| **Nintendo 3DS** | `3ds.zip` ou `boot9.bin`, `boot9_prot.bin` | 64 KiB (65.536 B) ou 32 KiB (32.768 B) | Lido solto ou direto em memória de `.zip`; valida SHA-256 retail e extrai automaticamente os 20 slots KeyX `0x2C..0x3F` em memória |
| **Nintendo 3DS** | `3ds.zip` ou `boot11.bin`, `boot11_prot.bin` | 64 KiB (65.536 B) ou 32 KiB (32.768 B) | Lido solto ou direto em memória de `.zip`; valida tamanho e SHA-256 retail |
| **Nintendo 3DS** | `shared_font.bin` (solto ou dentro de `.zip`, ex.: `CTRPF-SP.zip`) | ~3,2 MiB (cabeçalho `CFNU`) | Opcional, recomendado para textos fiéis nos menus dos jogos; preservado no mapeamento `svcMapMemoryBlock (0x1F)` |
| **Nintendo 3DS** | `seeddb.bin` (solto ou em `.zip`) | Múltiplo de 32 B (+ cabeçalho 16 B) | Opcional (para títulos 9.6+ que usam seed criptográfica) |
| **GameCube** | `GCN_BIOS.zip` (`USA/IPL.bin`, `EUR/IPL.bin`, `JAP/IPL.bin`) ou `IPL.bin`, `ipl.bin`, `ipl_usa.bin`, `ipl_eur.bin`, `ipl_jap.bin`, `gc_ipl.bin` | 2 MiB (2.097.152 B) | Opcional: quando presente e válido, seleciona a região do disco; se ausente, usa inicialização HLE |
| **GameCube** | `dsp_rom.bin` e `dsp_coef.bin` (soltos ou em `.zip`) | 8 KiB (8.192 B) e 4 KiB (4.096 B) | Opcionais: validados no assistente de BIOS para futuro DSP LLE (áudio HLE funciona sem eles) |

### Mensagens de validação (3DS e GameCube)

- **Arquivo aceito:** mostra caminho, origem (arquivo solto ou entrada dentro de `GCN_BIOS.zip`), tamanho exato e número de slots de chave AES carregados no 3DS.
- **Ausente:** informa o nome esperado e explica se o console ainda pode abrir homebrews/imagens decifradas (3DS) ou boot HLE (GameCube).
- **Tamanho inválido ou chave malformada:** mostra o arquivo, os bytes encontrados vs. o tamanho esperado (ou a linha inválida de `aes_keys.txt`) em português, sem derrubar o aplicativo.

## Firmware experimental de Nintendo DS e Nintendo 64

No desktop, DS e N64 usam por padrão a mesma pasta externa `BIOS/`. A compilação não precisa dessa pasta e os instaladores não distribuem seu conteúdo. A localização depende de como você abre o TouEmu.

| Como você abre | Onde colocar `BIOS/` |
| --- | --- |
| Projeto Maven, classes ou JAR em `ui/target/` | Na raiz do projeto, ao lado do `pom.xml` principal |
| JAR copiado para outro local | Ao lado do JAR |
| Windows instalado | Ao lado de `TouEmu.exe` |
| Linux instalado | Na raiz da instalação, ao lado de `bin/` |

Se a instalação exigir permissão de administrador ou você já tiver uma pasta própria, abra **Arquivo → BIOS** e escolha **Selecionar pasta de firmware do DS…** ou **Selecionar pasta de firmware do N64…**. A escolha substitui a pasta padrão desse console e fica salva em `~/.emulador/config.properties` nas chaves `firmware.nds.directory` e `firmware.n64.directory`. A opção `--bios-dir DIRETÓRIO` substitui a escolha salva durante a sessão até você selecionar outra pasta. Reabra o cartucho para conferir o diagnóstico.

Cada console usa uma única pasta por vez. Não há busca automática em Downloads, em `~/.emulador/bios/` ou em subpastas. O [Android](ANDROID.md#nintendo-ds-e-nintendo-64-no-celular) mantém pastas privadas separadas e ainda não oferece o seletor de firmware.

| Console | Arquivo | Tamanho esperado |
| --- | --- | --- |
| DS | `bios7.bin`, `biosnds7.rom`, `bios_arm7.bin`, `nds_bios7.bin` | 16 KiB (16.384 bytes) |
| DS | `bios9.bin`, `biosnds9.rom`, `bios_arm9.bin`, `nds_bios9.bin` | 4 KiB (4.096 bytes) |
| DS | `firmware.bin`, `firmware.rom`, `nds_firmware.bin` | 256 KiB (262.144 bytes) |
| N64 | `pif.rom`, opcional | 1.984 bytes |

### Como o DS encontra os arquivos

Coloque os arquivos soltos ou um pacote ZIP (`Nintendo DS Bios and Firmware.zip`, `ds_bios.zip` ou `nds_bios.zip`) diretamente na pasta ativa. O desktop dá preferência aos arquivos soltos válidos.

O [leitor do DS](../nds/src/main/java/org/emu/nds/DsFirmware.java) aceita extensões `.bin` e `.rom` sem distinguir maiúsculas e minúsculas. Ignora espaços, pontos, hífens, parênteses e sublinhados no nome. Na mesma pasta, prefere `bios7.bin`, `bios9.bin` e `firmware.bin`. Se uma cópia tiver tamanho incorreto, mostra o caminho, a contagem de bytes e o tamanho esperado e continua procurando. O relatório indica quais arquivos foram usados. Em telas menores, role o texto para ver todas as linhas.

Para cada componente ainda ausente ou inválido, o [leitor do desktop](../ui/src/main/java/org/emu/ui/DsBiosArchive.java) usa `java.util.zip` padrão do JDK (sem bibliotecas proprietárias/UnRAR) para ler apenas `bios7.bin`/`biosnds7.rom`, `bios9.bin`/`biosnds9.rom` e `firmware.bin` na raiz do ZIP em memória. Se você possuir um pacote `.rar` legado, extraia os três arquivos diretamente na pasta `BIOS/` (ou compacte-os em `Nintendo DS Bios and Firmware.zip`). Mantenha os arquivos pessoais fora do Git.

### Inicialização direta do DS

**Arquivo aceito** confirma a leitura e o tamanho esperado. Na janela principal, consulte **Arquivo → BIOS → Verificar BIOS do DS…**. A inicialização direta copia as seções do cartucho, sem abrir o menu do firmware. Com os arquivos disponíveis, os núcleos usam as BIOS para interrupções e chamadas de sistema. O ARM7 também lê o firmware via SPI e usa a calibração de toque. A BIOS ARM7 fornece os dados necessários para decifrar cartuchos protegidos.

- **Sem criptografia** — Imagens sem área segura, áreas vazias e imagens já decifradas podem iniciar sem os três arquivos. O TouEmu reconhece o marcador de área já verificada e evita uma segunda decifração.
- **Com criptografia** — Para a [área segura do DS](https://mgba-emu.github.io/gbatek/#dscartridgesecurearea), o núcleo confere o CRC16 declarado antes da decifração. A [implementação KEY1](../nds/src/main/java/org/emu/nds/DsSecureArea.java) combina dados da BIOS ARM7 local com o identificador do cartucho, decifra os primeiros 2 KiB e valida a identificação interna antes de carregar as seções ARM9 e ARM7. A preparação ocorre em uma cópia privada em memória. A ROM, o ZIP e o identificador dos saves continuam inalterados.
- **Falha ao abrir** — Se faltar a BIOS ARM7 necessária, selecione a pasta correta. Se a verificação de integridade falhar, confira o cartucho. Se a identificação interna falhar, confira também o conteúdo da BIOS ARM7. A ausência de CRC em imagens caseiras permite o carregamento de código comum sem uma identificação válida de área cifrada.

A preparação da área segura não cobre o modo DSi nem garante que o jogo seja executável. Sem os arquivos, a emulação parcial de serviços e a calibração padrão permitem testar alguns homebrews. Outros programas podem parar. [Validação do DS](ESTADO-DO-PROJETO.md#marco-2--nintendo-ds-na-janela-principal)

### Inicialização do N64

O [N64](../n64/src/main/java/org/emu/n64/N64Console.java) usa boot HLE como padrão, mesmo sem `pif.rom`. A PIF ROM é inspecionada e ainda não é executada. Para [variantes reconhecidas do IPL3](https://fileformats.org/code/firmware/n64/cic/), o núcleo simula a transferência inicial de 1 MiB para a RAM e inicia o programa. Para as demais, executa o código de inicialização do próprio cartucho na memória do RSP. Os arquivos do acessório **Mr. Backup Z64** têm outro formato e não servem como `pif.rom`.

[Referência do DS](https://mgba-emu.github.io/gbatek/) · [Mapa de memória do N64](https://n64.readthedocs.io/) · [Manual do Mr. Backup Z64](https://www.manualslib.com/manual/889946/Harrison-Electronics-Mr-Backup-Z64.html)

## GBA, GB/GBC e NES

| Console | Nome padrão do binário e da entrada ZIP | Nome padrão do ZIP | Tamanho |
| --- | --- | --- | ---: |
| Game Boy Advance | `gba_bios.bin` | `gba_bios.zip` | 16.384 bytes |
| Game Boy / Game Boy Color | `gbc_bios.bin` | `GBC Bios (gbc_bios.bin).zip` | 2.304 bytes |
| NES | Sem BIOS | Sem BIOS | — |

### Seleção e ordem de busca

1. Se a execução recebeu `--bios-dir DIRETÓRIO`, procure no diretório indicado para GBA e GBC.
2. Sem essa opção para o console, use o caminho salvo em `~/.emulador/config.properties`, nas chaves `bios.gba` e `bios.gbc`.
3. Sem um caminho explícito ou salvo, procure em `~/.emulador/bios/`. Se nenhum candidato for encontrado ali, procure em `BIOS/` no diretório de execução.

Em cada diretório pesquisado, o ZIP tem preferência sobre o binário. Depois que um caminho é escolhido, a validação usa esse caminho mesmo. Por exemplo, um ZIP preferido e inválido leva à inicialização direta, ainda que um binário solto esteja ao lado. Se nenhuma das pastas padrão contiver o firmware, o rodapé aponta para o nome do binário em `~/.emulador/bios/`. Um arquivo binário escolhido manualmente pode ter outro nome. Um ZIP de BIOS precisa conter exatamente uma entrada com o nome interno da tabela, sem distinção entre maiúsculas e minúsculas e com subpastas permitidas.

A pasta pessoal vem de `System.getProperty("user.home")`. O prefixo `~/` é expandido. Caminhos relativos no arquivo de configuração partem de `~/.emulador/`. Caminhos relativos de `--bios-dir` partem do diretório de execução. Em **Arquivo → BIOS**, a seleção grava o caminho absoluto em um arquivo temporário e substitui o arquivo de configuração. A seleção também encerra, para aquele console, a substituição por `--bios-dir` na sessão atual. Se o console estiver aberto, a janela recarrega o cartucho com a nova seleção.

Exemplo de `config.properties` com caminhos relativos:

```properties
bios.gba=bios/gba_bios.bin
bios.gbc=bios/gbc_bios.bin
```

### Validação e mensagens

`BootRom` testa o tamanho do binário. Para ZIP, também verifica a presença de uma única entrada com o nome esperado, o tamanho descompactado e o CRC. O núcleo ainda valida a imagem recebida. Com BIOS aceita, a CPU parte do endereço `0x00000000`. Na inicialização direta, o GBA usa o ponto de entrada do cartucho e o GB/GBC inicia em `0x0100`. O NES não pede caminho de BIOS.

| Resultado | Mensagem no rodapé | Comportamento |
| --- | --- | --- |
| Firmware aceito | Sem mensagem | Executa o boot |
| Arquivo ausente | `BIOS não encontrada em <caminho>: usando inicialização direta` | Inicialização direta |
| Tamanho incorreto | `BIOS inválida (tamanho X, esperado Y)` | Inicialização direta |
| ZIP inválido | `ZIP de BIOS inválido em <caminho>: usando inicialização direta` | Inicialização direta |
| Conteúdo rejeitado ou caminho que não é arquivo regular, fora do caso ZIP | `BIOS inválida em <caminho>: usando inicialização direta` | Inicialização direta |
| NES | `O NES inicia pelo cartucho.` | O binjnes executa o cartucho sem BIOS |

Erros de configuração ou de leitura, como permissão negada, podem interromper o carregamento e aparecer em diálogo. Se o caminho salvo se tornou obsoleto ao mover o arquivo, selecione a nova localização pelo menu.

[Resolução dos caminhos em BiosSettings](../ui/src/main/java/org/emu/ui/BiosSettings.java) · [Validação em BootRom](../core/src/main/java/org/emu/core/BootRom.java) · [Mensagens da janela](../ui/src/main/java/org/emu/ui/EmulatorWindow.java).
