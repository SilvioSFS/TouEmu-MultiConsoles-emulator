# Arquitetura do TouEmu

O [POM raiz](../pom.xml) agrega cinco módulos Maven. GBA, GBC e NES dependem de `core`. A interface depende dos quatro módulos.

| Módulo | Responsabilidade | Tipos principais |
| --- | --- | --- |
| [core](../core) | Leitura de cartuchos e BIOS, contratos de emulação, caminhos de saves e integração JNI do mGBA | `RomLoader`, `RomImage`, `BootRom`, `Console`, `Video`, `Input`, `InputState`, `SaveStorage`, `MgbaConsole` |
| [gba](../gba) | Associa ROM de GBA ao mGBA, com a configuração de BIOS de 16.384 bytes | `GbaConsole` |
| [gbc](../gbc) | Associa ROM de GB/GBC ao mGBA, com a configuração de boot ROM de 2.304 bytes | `GbcConsole` |
| [nes](../nes) | Mantém o cartucho validado e a entrada, com imagem provisória de 256 × 240 | `NesConsole`, `BlankVideo` |
| [ui](../ui) | Inicialização, menus Swing, desenho Java2D, configurações e leitura de teclado e gamepad | `Main`, `EmulatorWindow`, `DisplayPanel`, `RetroTheme`, `BiosSettings`, `InputController`, `InputBindings`, `InputDialog`, `GamepadBackend` |

`Cpu` define reset e avanço por ciclos. `Memory` define leitura e escrita de bytes. `Audio` define a interface para consumir PCM. A implementação Java do mGBA usa `Console` e `Video` e delega CPU e memória ao núcleo C. A ponte limpa os buffers de áudio sem encaminhá-los a um dispositivo de saída. `SaveStorage` oferece um contrato e funções de caminho, sem serviço de persistência ligado à sessão.

O diretório `src/main/resources/archetype-resources/` contém arquivos de modelo do Maven. A aplicação é compilada pelos cinco módulos indicados no POM raiz.

## Da ROM à tela

```mermaid
flowchart LR
    A["Menu Abrir ROM ou linha de comando"] --> B["EmulatorWindow · SwingWorker"]
    B --> C["RomLoader · arquivo solto ou ZIP"]
    C --> D["RomImage · tipo, origem e bytes"]
    D --> E["GbaConsole ou GbcConsole · BIOS e mGBA"]
    D --> F["NesConsole · imagem provisória"]
    E --> G["Timer Swing · avanço de quadros"]
    G --> H["DisplayPanel · BufferedImage"]
    F --> H
    H --> I["Java2D · moldura, escala, filtro e scanlines"]
```

1. `Main` interpreta `--bios-dir`, `--help` e um caminho opcional de ROM. Abre a janela na thread de eventos do Swing. Pelo menu ou pela linha de comando, `EmulatorWindow` inicia o carregamento em um `SwingWorker`.
2. `RomLoader` usa a extensão para escolher a validação do cabeçalho. Para ZIPs com várias candidatas, a janela apresenta a lista na thread de eventos e inicia a leitura em segundo plano após a escolha. `RomImage` conserva o caminho externo e, quando aplicável, o caminho interno da entrada.
3. A janela instancia a classe do console. Para GBA e GB/GBC, `BiosSettings` resolve o caminho do firmware e `BootRom` verifica o arquivo. `MgbaConsole` entrega ROM e BIOS à ponte [mgba_bridge.c](../core/src/main/native/mgba_bridge.c) em memória. A ponte configura a sessão e o reset do núcleo.
4. Com a sessão pronta, `EmulatorWindow` libera a anterior, associa a entrada e exibe o primeiro framebuffer. Se o console fornece uma taxa de quadros positiva, um `Timer` do Swing chama `runFrame()` conforme o período do console. `MgbaConsole` converte os botões para uma máscara, e a ponte executa um quadro e devolve pixels ARGB.
5. `DisplayPanel` copia os pixels para uma `BufferedImage` e solicita a repintura. Java2D usa a escala, o filtro e as scanlines escolhidos. O rodapé mede os quadros executados. `NesConsole` fornece `BlankVideo` e usa a taxa padrão zero, que deixa o loop desativado.

`InputController` consulta os dispositivos do GLFW e recebe eventos de teclado na thread de eventos do Swing. O controle atual recebe as ações pela interface `Input`. O diálogo de configuração usa o mesmo conjunto de ações.

## Build e dependências

- O POM raiz fixa `maven.compiler.release=17` e UTF-8. Gerencia Clean 3.2.0, Resources 3.4.0, Compiler 3.14.1, Surefire 3.5.4 e JAR 3.5.0.
- [core/pom.xml](../core/pom.xml) usa Exec Maven Plugin 3.5.0 em `generate-resources`. O [CMakeLists.txt](../core/src/main/native/CMakeLists.txt) busca o mGBA 0.10.5 com SHA-256 fixado e liga a biblioteca do mGBA à ponte compartilhada `touemu_mgba`.
- [ui/pom.xml](../ui/pom.xml) usa LWJGL e GLFW 3.4.3, com dependências nativas para Linux e Windows x64 e ARM64. A biblioteca do mGBA é compilada para a plataforma do build. Assembly Plugin 3.7.1 gera o JAR com dependências e define `org.example.touemu.ui.Main` como entrada. Os perfis de instalação estão descritos em [Instaladores](INSTALADORES.md).

## Como adicionar um console

1. Crie o módulo Maven que depende de `core`, registre-o no POM raiz e declare sua dependência no POM de `ui`.
2. Adicione o tipo a `ConsoleType`. Inclua extensões, leitura de cabeçalho e validações no `RomLoader`. O reconhecimento do ZIP reutiliza as extensões do carregador. Atualize também o filtro do seletor na janela.
3. Implemente `Console`. Conecte o cartucho e o reset ao núcleo, forneça a taxa de quadros, implemente `runFrame()`, retorne o framebuffer por `Video`, receba ações por `Input` e libere os recursos em `close()`. Para firmware externo, integre `BootRom` e `BiosSettings`.
4. Registre o console na criação de sessões em `EmulatorWindow`, no rodapé, na moldura de `DisplayPanel` e na lista inicial. Valide um cartucho solto, um em ZIP, um cabeçalho inválido e a renderização. Verifique o boot com e sem firmware quando aplicável.
