# Arquitetura do TouEmu

O [POM raiz](../pom.xml) agrega cinco módulos Maven. GBA, GBC e NES dependem de `core`. A interface depende dos quatro módulos.

| Módulo | Responsabilidade | Tipos principais |
| --- | --- | --- |
| [core](../core) | Leitura de cartuchos e BIOS, contratos de emulação, caminhos de saves e build das bibliotecas JNI | `RomLoader`, `RomImage`, `BootRom`, `Console`, `Video`, `Audio`, `Input`, `InputState`, `SaveStorage`, `MgbaConsole`, `NativeLibrary` |
| [gba](../gba) | Associa ROM de GBA ao mGBA, com a configuração de BIOS de 16.384 bytes | `GbaConsole` |
| [gbc](../gbc) | Associa ROM de GB/GBC ao mGBA, com a configuração de boot ROM de 2.304 bytes | `GbcConsole` |
| [nes](../nes) | Associa a ROM de NES ao binjnes, com CPU, PPU, APU e entrada | `NesConsole` |
| [ui](../ui) | Inicialização, menus Swing, desenho Java2D, loop de emulação, áudio desktop e entrada | `Main`, `EmulatorWindow`, `DisplayPanel`, `EmulationLoop`, `AudioMenu`, `AudioOutput`, `InputController` |

`Cpu` define reset e avanço por ciclos. `Memory` define leitura e escrita de bytes. `Audio` expõe PCM16, taxa de amostragem e controle dos geradores de som. As implementações de `Console` delegam a emulação aos núcleos em C. `SaveStorage` oferece um contrato e funções de caminho, sem serviço de persistência ligado à sessão.

O diretório `src/main/resources/archetype-resources/` contém arquivos de modelo do Maven. A aplicação é compilada pelos cinco módulos indicados no POM raiz.

## Da ROM à tela

```mermaid
flowchart LR
    A["Menu Abrir ROM ou linha de comando"] --> B["EmulatorWindow · SwingWorker"]
    B --> C["RomLoader · arquivo solto ou ZIP"]
    C --> D["RomImage · tipo, origem e bytes"]
    D --> E["GbaConsole ou GbcConsole · BIOS e mGBA"]
    D --> F["NesConsole · binjnes"]
    E --> G["EmulationLoop · avanço de quadros"]
    F --> G
    G --> H["DisplayPanel · BufferedImage"]
    G --> J["Buffer circular PCM16 · Java Sound"]
    H --> I["Java2D · moldura, escala, filtro e scanlines"]
```

1. `Main` interpreta `--bios-dir`, `--help` e um caminho opcional de ROM. Abre a janela na thread de eventos do Swing. Pelo menu ou pela linha de comando, `EmulatorWindow` inicia o carregamento em um `SwingWorker`.
2. `RomLoader` usa a extensão para escolher a validação do cabeçalho. Para ZIPs com várias candidatas, a janela apresenta a lista na thread de eventos e inicia a leitura em segundo plano após a escolha. `RomImage` conserva o caminho externo e, quando aplicável, o caminho interno da entrada.
3. A janela instancia a classe do console. `BiosSettings` e `BootRom` resolvem o firmware do GBA ou GB/GBC, e `MgbaConsole` entrega ROM e BIOS ao JNI. `NesConsole` entrega os bytes do cartucho à ponte do binjnes. [Ponte mGBA](../core/src/main/native/mgba_bridge.c) · [Ponte binjnes](../core/src/main/native/nes_bridge.c)
4. `EmulationLoop` executa quadros em uma thread dedicada, usando a taxa do console. A cada quadro drena o PCM e publica a imagem mais recente na thread Swing. A pausa, o reset e a troca de cartucho interrompem o loop antes de alterar o núcleo.
5. `DisplayPanel` copia os pixels para uma `BufferedImage` e solicita a repintura. Java2D usa a escala, o filtro e as scanlines escolhidos. O rodapé mede os quadros executados.

`AudioOutput` consome PCM16 em outra thread por uma `SourceDataLine` de Java Sound. O consumidor inicia com uma fila curta e ajusta o ganho gradualmente. O loop corrige pequenas diferenças de relógio do dispositivo pela ocupação da fila. O NES produz PCM mono, duplicado na saída estéreo do desktop.

`InputController` consulta os dispositivos do SDL3 e recebe eventos de teclado na thread de eventos do Swing. Ele resolve os perfis, envia os botões para cada porta `Input` disponível e encaminha os atalhos do jogador 1 para os menus. O mGBA sinaliza quando um cartucho pede vibração e a interface envia os pulsos ao SDL3.

`LinkedConsole` agrupa duas instâncias do mGBA no mesmo loop de emulação e compõe os dois quadros lado a lado. A ponte nativa alterna o avanço dos núcleos conforme as esperas e os eventos do subsistema serial do mGBA.

## Build e dependências

- O POM raiz fixa `maven.compiler.release=17` e UTF-8. Gerencia Clean 3.2.0, Resources 3.4.0, Compiler 3.14.1, Surefire 3.5.4 e JAR 3.5.0.
- O POM de `core` usa Exec Maven Plugin 3.5.0 em `generate-resources`. O CMake verifica o SHA-256 dos fontes e compila `touemu_mgba` com mGBA 0.10.5 e `touemu_nes` com os fontes de emulação do binjnes. [POM](../core/pom.xml) · [CMake](../core/src/main/native/CMakeLists.txt) · [Integração binjnes](../core/src/main/native/binjnes.cmake)
- O POM de `ui` usa a integração SDL3 do LWJGL 3.4.3, com dependências nativas para Linux e Windows x64 e ARM64. Assembly Plugin 3.7.1 gera o JAR com dependências e define `org.example.touemu.ui.Main` como entrada. [POM](../ui/pom.xml) · [Instaladores](INSTALADORES.md)
- O aplicativo Android compila os mesmos fontes Java de `core`, `gba`, `gbc` e `nes` com Gradle. O CMake usa o NDK para as mesmas pontes nativas. O Android fornece desenho, som, entrada e seleção de arquivos por APIs do sistema. [Módulo Android](ANDROID.md)

## Como adicionar um console

1. Crie o módulo Maven que depende de `core`, registre-o no POM raiz e declare sua dependência no POM de `ui`.
2. Adicione o tipo a `ConsoleType`. Inclua extensões, leitura de cabeçalho e validações no `RomLoader`. O reconhecimento do ZIP reutiliza as extensões do carregador. Atualize também o filtro do seletor na janela.
3. Implemente `Console`. Conecte o cartucho e o reset ao núcleo, forneça a taxa de quadros, implemente `runFrame()`, retorne o framebuffer por `Video` e o PCM por `Audio`, receba ações por `Input` e libere os recursos em `close()`. Para firmware externo, integre `BootRom` e `BiosSettings`.
4. Registre o console na criação de sessões em `EmulatorWindow`, no rodapé, na moldura de `DisplayPanel` e na lista inicial. Valide um cartucho solto, um em ZIP, um cabeçalho inválido e a renderização. Verifique o boot com e sem firmware quando aplicável.
