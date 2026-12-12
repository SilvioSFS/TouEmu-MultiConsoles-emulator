# BIOS e boot ROM

## Firmware experimental de Nintendo DS e Nintendo 64

No desktop, use **Arquivo → BIOS → Selecionar pasta de firmware do DS…** ou **Selecionar pasta de firmware do N64…**. Os caminhos são independentes. As pastas padrão são `~/.emulador/bios/nds/` e `~/.emulador/bios/n64/`. Extraia os arquivos para uma pasta externa ao repositório e selecione essa pasta.

| Console | Arquivo | Tamanho esperado |
| --- | --- | --- |
| DS | `bios7.bin` ou `biosnds7.rom` | 16 KiB |
| DS | `bios9.bin` ou `biosnds9.rom` | 4 KiB |
| DS | `firmware.bin` | 256 KiB |
| N64 | `pif.rom`, opcional | 1.984 bytes |

O desktop inspeciona os arquivos e informa a disponibilidade. Pela API de CPU, o DS carrega diretamente as seções ARM9 e ARM7 sem criptografia. O N64 copia o bloco de boot do cartucho para a memória do RSP e inicia ali a CPU principal. A execução das BIOS do DS, do firmware do DS e da PIF do N64 está pendente. Os firmwares do acessório Mr. Backup Z64 têm outro formato. [Referência do DS](https://mgba-emu.github.io/gbatek/) · [Mapa de memória do N64](https://n64.readthedocs.io/) · [Manual do Mr. Backup Z64](https://www.manualslib.com/manual/889946/Harrison-Electronics-Mr-Backup-Z64.html)

| Console | Nome padrão do binário e da entrada ZIP | Nome padrão do ZIP | Tamanho |
| --- | --- | --- | ---: |
| Game Boy Advance | `gba_bios.bin` | `gba_bios.zip` | 16.384 bytes |
| Game Boy / Game Boy Color | `gbc_bios.bin` | `GBC Bios (gbc_bios.bin).zip` | 2.304 bytes |
| NES | Sem BIOS | Sem BIOS | — |

## Seleção e ordem de busca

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

## Validação e mensagens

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

[Resolução dos caminhos em BiosSettings](../ui/src/main/java/org/example/touemu/ui/BiosSettings.java) · [Validação em BootRom](../core/src/main/java/org/example/touemu/core/BootRom.java) · [Mensagens da janela](../ui/src/main/java/org/example/touemu/ui/EmulatorWindow.java).
