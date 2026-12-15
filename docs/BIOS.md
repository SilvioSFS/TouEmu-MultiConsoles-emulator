# BIOS e boot ROM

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

Coloque os arquivos soltos ou o pacote `Nintendo DS Bios and Firmware.rar` diretamente na pasta ativa. O desktop dá preferência aos arquivos soltos válidos.

O [leitor do DS](../nds/src/main/java/org/example/touemu/nds/DsFirmware.java) aceita extensões `.bin` e `.rom` sem distinguir maiúsculas e minúsculas. Ignora espaços, pontos, hífens, parênteses e sublinhados no nome. Na mesma pasta, prefere `bios7.bin`, `bios9.bin` e `firmware.bin`. Se uma cópia tiver tamanho incorreto, mostra o caminho, a contagem de bytes e o tamanho esperado e continua procurando. O relatório indica quais arquivos foram usados. Em telas menores, role o texto para ver todas as linhas.

Para cada componente ainda ausente ou inválido, o [leitor do desktop](../ui/src/main/java/org/example/touemu/ui/DsBiosArchive.java) usa [Junrar](https://github.com/junrar/junrar) para ler apenas `biosnds7.rom`, `biosnds9.rom` e `firmware.bin` na raiz desse RAR. Os dados ficam em memória. Se o pacote tiver senha, volumes ou subpastas, extraia manualmente os três arquivos na pasta ativa. Mantenha os arquivos pessoais fora do Git.

### Inicialização direta do DS

**Arquivo aceito** confirma a leitura e o tamanho esperado. Na janela principal, consulte **Arquivo → BIOS → Verificar BIOS do DS…**. A inicialização direta copia as seções do cartucho, sem abrir o menu do firmware. Com os arquivos disponíveis, os núcleos usam as BIOS para interrupções e chamadas de sistema. O ARM7 também lê o firmware via SPI e usa a calibração de toque. A BIOS ARM7 fornece os dados necessários para decifrar cartuchos protegidos.

- **Sem criptografia** — Imagens sem área segura, áreas vazias e imagens já decifradas podem iniciar sem os três arquivos. O TouEmu reconhece o marcador de área já verificada e evita uma segunda decifração.
- **Com criptografia** — Para a [área segura do DS](https://mgba-emu.github.io/gbatek/#dscartridgesecurearea), o núcleo confere o CRC16 declarado antes da decifração. A [implementação KEY1](../nds/src/main/java/org/example/touemu/nds/DsSecureArea.java) combina dados da BIOS ARM7 local com o identificador do cartucho, decifra os primeiros 2 KiB e valida a identificação interna antes de carregar as seções ARM9 e ARM7. A preparação ocorre em uma cópia privada em memória. A ROM, o ZIP e o identificador dos saves continuam inalterados.
- **Falha ao abrir** — Se faltar a BIOS ARM7 necessária, selecione a pasta correta. Se a verificação de integridade falhar, confira o cartucho. Se a identificação interna falhar, confira também o conteúdo da BIOS ARM7. A ausência de CRC em imagens caseiras permite o carregamento de código comum sem uma identificação válida de área cifrada.

A preparação da área segura não cobre o modo DSi nem garante que o jogo seja executável. Sem os arquivos, a emulação parcial de serviços e a calibração padrão permitem testar alguns homebrews. Outros programas podem parar. [Validação do DS](ESTADO-DO-PROJETO.md#marco-2--nintendo-ds-na-janela-principal)

### Inicialização do N64

O [N64](../n64/src/main/java/org/example/touemu/n64/N64Console.java) usa boot HLE como padrão, mesmo sem `pif.rom`. A PIF ROM é inspecionada e ainda não é executada. Para [variantes reconhecidas do IPL3](https://fileformats.org/code/firmware/n64/cic/), o núcleo simula a transferência inicial de 1 MiB para a RAM e inicia o programa. Para as demais, executa o código de inicialização do próprio cartucho na memória do RSP. Os arquivos do acessório **Mr. Backup Z64** têm outro formato e não servem como `pif.rom`.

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

[Resolução dos caminhos em BiosSettings](../ui/src/main/java/org/example/touemu/ui/BiosSettings.java) · [Validação em BootRom](../core/src/main/java/org/example/touemu/core/BootRom.java) · [Mensagens da janela](../ui/src/main/java/org/example/touemu/ui/EmulatorWindow.java).
