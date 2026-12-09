# TouEmu

TouEmu é um projeto de emulador multiconsole em Java para Linux e Windows. A janela retrô identifica cartuchos pela extensão e pelo cabeçalho, exibe uma moldura própria para cada console e permite configurar a BIOS e o vídeo.

| Console | ROM aceita | Recurso disponível |
| --- | --- | --- |
| Game Boy Advance | `.gba` ou `.zip` com `.gba` | Carregamento de cartucho e da BIOS |
| Game Boy / Game Boy Color | `.gb`, `.gbc` ou `.zip` com um desses formatos | Carregamento de cartucho e da boot ROM |
| NES | `.nes` ou `.zip` com `.nes` | Carregamento de cartucho |

A execução dos jogos depende da implementação dos núcleos de emulação. Nesta versão, a tela usa um framebuffer provisório preto e o indicador de FPS fica indisponível. **Use ROMs e BIOS dos seus próprios cartuchos e consoles. Esses arquivos não acompanham o TouEmu.**

![Tela inicial do TouEmu com logotipo e botão para abrir ROM](docs/tela-inicial.png)

Veja também a [janela com um cartucho sintético de NES carregado](docs/cartucho-nes.png).

**Bibliotecas escolhidas** — Swing/Java2D para menus, teclado e escala por vizinho mais próximo, Java Sound para saída PCM e GLFW via LWJGL para mapeamento e conexão de controles em tempo de execução no Linux. [Java Desktop](https://docs.oracle.com/en/java/javase/17/docs/api/java.desktop/module-summary.html), [GLFW Input Guide](https://www.glfw.org/docs/latest/input_guide.html).

## Baixar e instalar

Na página de [releases do GitHub](../../releases), abra a versão desejada e escolha o instalador em **Assets**. Os dois instaladores incluem o runtime Java.

### Linux Mint e Ubuntu

O `.deb` é gerado para Linux de 64 bits. Baixe o arquivo em Linux Mint 22, Ubuntu 24.04 ou uma versão posterior compatível. Abra um terminal na pasta do download e execute o comando abaixo, usando o nome do arquivo baixado. Depois da instalação, abra **TouEmu** no menu de aplicativos.

```bash
sudo apt install ./touemu_0.1.0-1_amd64.deb
```

### Windows

Baixe o instalador `.exe` de 64 bits e execute-o. No assistente, mantenha a opção do menu Iniciar selecionada e escolha se deseja um atalho na área de trabalho. Abra **TouEmu** pelo menu Iniciar.

## Compilar e executar

Execute os comandos a partir da raiz do projeto, em uma sessão gráfica com JDK 17 ou superior e Maven 3.6.3 ou superior.

```bash
mvn clean verify
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar
```

O módulo `core` reúne os contratos `Console`, `Cpu`, `Memory`, `Video`, `Audio`, `Input` e `SaveStorage` e o carregador de ROMs. Os módulos `gba`, `gbc` e `nes` fornecem o cartucho, a configuração de boot e o vídeo inicial de cada console. O módulo `ui` contém a janela e empacota os módulos em um JAR executável.

### Gerar o instalador

Use um JDK com `jpackage` no sistema de destino. No Linux Mint ou Ubuntu, instale `fakeroot` e as ferramentas do pacote `dpkg-dev`. No Windows, use WiX Toolset 3 com `candle.exe` e `light.exe` no `PATH` para builds com JDK 17 ou 21. [Guia do jpackage](https://docs.oracle.com/en/java/javase/21/jpackage/packaging-overview.html).

```bash
# Linux Mint ou Ubuntu
sudo apt install fakeroot dpkg-dev
mvn -Pinstaller clean verify
```

No Windows, execute `mvn -Pinstaller clean verify` no PowerShell. Os instaladores são gravados em `ui/target/installers/`.

Para gerar e instalar o `.deb` a partir de outro diretório, substitua `/caminho/para/TouEmu` pelo caminho da pasta que contém o `pom.xml` principal.

```bash
projeto="/caminho/para/TouEmu"
mvn -f "$projeto/pom.xml" -Pinstaller clean verify
sudo apt install "$projeto/ui/target/installers/touemu_0.1.0-1_amd64.deb"
```

## BIOS e boot ROM

Em **Arquivo → BIOS**, você pode selecionar um binário ou ZIP de BIOS para cada console. O TouEmu grava os caminhos em `~/.emulador/config.properties` (`bios.gba` e `bios.gbc`) e recarrega o boot do cartucho aberto se ele for do console escolhido. O JAR é distribuído sem arquivos de BIOS e sem cartuchos.

Sem um caminho configurado, o TouEmu procura em `~/.emulador/bios/` e depois na pasta `BIOS/` do diretório de execução. Em cada pasta, procura primeiro o ZIP e depois o binário solto. Ao abrir o TouEmu na raiz do projeto, os ZIPs abaixo já presentes em `BIOS/` são carregados diretamente, sem extração.

| Console | ZIP detectado automaticamente | Binário | Tamanho do binário |
| --- | --- | --- | ---: |
| GBA | `gba_bios.zip` | `gba_bios.bin` | 16 384 bytes |
| Game Boy / Game Boy Color | `GBC Bios (gbc_bios.bin).zip` | `gbc_bios.bin` | 2 304 bytes |
| NES | | Inicia pelo cartucho | |

Use `--bios-dir` para substituir os caminhos salvos naquela execução, com os nomes da tabela. Caminhos relativos nessa opção partem do diretório de execução. Em `config.properties`, caminhos relativos partem de `~/.emulador/`. Os dois aceitam `~/` no início do caminho.

```bash
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar --bios-dir "$PWD/BIOS"
```

Ao abrir um cartucho, confira o rodapé. Uma BIOS válida por tamanho exibe seu caminho completo. Se o arquivo estiver ausente, o aviso mostra o caminho procurado. Para um arquivo de tamanho incorreto, o rodapé informa os tamanhos encontrado e esperado. Nos dois casos, a aplicação seleciona a inicialização direta e mantém o cartucho aberto. Nesta etapa, a aplicação carrega o binário e registra a escolha de boot. A execução da BIOS e da inicialização direta depende da implementação de cada console.

## Controles e teste da interface

1. No menu **Arquivo → Abrir ROM…** (`Ctrl+O`), selecione um cartucho `.gba`, `.gb`, `.gbc`, `.nes` ou um `.zip` com um desses formatos. O rodapé mostra o console detectado pela extensão e pelo cabeçalho e o estado do boot. Também é possível passar o caminho da ROM ou do ZIP como último argumento da linha de comando.
2. Use **Emulação → Pausar** para alternar o estado da sessão. **Resetar** limpa a tela e retoma a sessão com o mesmo cartucho.
3. Use **Tela → Escala** para escolher de **1× a 6×**. Se a imagem ultrapassar o monitor, as barras de rolagem permitem navegar sem reduzir a escala. Em **Tela → Filtro**, alterne entre **Pixel perfeito** e **Suavizado**. **Tela → Scanlines** ativa ou desativa o efeito. Compare as molduras abrindo uma ROM de cada console.
4. Abra um arquivo com cabeçalho truncado ou uma ROM com extensão de outro console. A janela deve indicar o erro e preservar o cartucho anterior.

O mapeamento de teclado e gamepad para jogos entra em uma etapa futura.

### Abrir uma ROM compactada

Um ZIP com uma única ROM compatível abre diretamente. Se houver várias, escolha uma pela lista de nomes e caminhos internos. O TouEmu lê apenas a ROM escolhida, em memória, com limite de 64 MiB descompactados. ZIPs vazios, corrompidos ou protegidos por senha geram uma mensagem no rodapé e mantêm o cartucho anterior.

Os caminhos reservados para saves e save states ficam em `~/.emulador/saves/` e usam o nome do cartucho dentro do ZIP, como `Exemplo.sav` e `Exemplo.state0`. Os núcleos ainda precisam implementar a gravação desses dados.

## Licença

O projeto é distribuído sob a [licença MIT](LICENSE). A fonte pixelada da interface tem licença SIL Open Font License 1.1. [Pixelify Sans](https://github.com/eifetx/Pixelify-Sans/tree/39df74aba80df8157546034b878e8be1eb565ced).
