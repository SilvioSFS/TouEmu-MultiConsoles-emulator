# TouEmu

TouEmu é um emulador de desktop em Java para Linux e Windows. A interface Swing usa um tema retrô, aceita cartuchos soltos ou em ZIP e oferece uma moldura para cada console. GBA e GB/GBC usam o núcleo nativo mGBA, e NES usa o binjnes.

| Console | Cartuchos aceitos, inclusive dentro de ZIP | Estado atual |
| --- | --- | --- |
| Game Boy Advance | `.gba` | Executa com BIOS ou inicialização direta |
| Game Boy / Game Boy Color | `.gb`, `.gbc` | Executa com boot ROM ou inicialização direta |
| NES | `.nes` com cabeçalho iNES ou NES 2.0 | Executa cartuchos aceitos pelo binjnes. A cobertura de mapeadores ainda é parcial |

![Tela inicial do TouEmu com o logo e os consoles disponíveis](docs/tela-inicial.png)

**Os instaladores e o JAR são gerados sem ROMs de jogos e sem arquivos de BIOS.** Use seus próprios cartuchos e BIOS. O histórico deste checkout ainda contém arquivos de BIOS rastreados pelo Git. Consulte o [estado do projeto](docs/ESTADO-DO-PROJETO.md) antes de preparar uma publicação.

## Baixar e instalar

Quando houver uma versão publicada, abra [Releases](../../releases) e procure os instaladores em **Assets**. O runtime Java é incluído pelo empacotador. A disponibilidade de uma Release e o funcionamento do instalador no Windows estão a confirmar.

**Linux Mint e Ubuntu.** Na pasta do download, instale o `.deb` com o nome do arquivo baixado. Abra **TouEmu** pelo menu de aplicativos.

```bash
sudo apt install ./touemu_0.1.0-1_amd64.deb
```

**Windows.** Execute o `.exe` baixado. O assistente está configurado para oferecer a escolha da pasta de instalação e dos atalhos. Abra **TouEmu** pelo menu Iniciar ou pelo atalho na área de trabalho, se criado.

## Compilar e executar

Na pasta que contém o [POM principal](pom.xml), use um JDK completo, Maven, CMake 3.24 ou superior e um compilador C/C++. O projeto compila para Java 17 e o workflow de referência usa o JDK 21. No Linux, `build-essential` fornece o compilador e as ferramentas de build. No Windows, use o Visual Studio Build Tools com a carga de trabalho de desenvolvimento para desktop em C++.

```bash
mvn clean verify
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar
```

O build compila o mGBA 0.10.5 e o binjnes para o sistema e a arquitetura da máquina e verifica o SHA-256 dos fontes. Para usar cópias locais, passe `-Dmgba.archive=/caminho/mgba-0.10.5.tar.gz` e `-Dbinjnes.source=/caminho/binjnes` para o Maven. Use os arquivos originais da revisão fixada no build. A janela requer uma sessão gráfica. [Opções de build](docs/INSTALADORES.md#build-com-código-fonte-local)

Para gerar o instalador no sistema de destino, use `mvn -Pinstaller clean verify`. Consulte [Instaladores](docs/INSTALADORES.md) para os pré-requisitos do `.deb` e do `.exe`.

## BIOS e boot ROM

Em **Arquivo → BIOS**, use **Selecionar BIOS do GBA…** ou **Selecionar boot ROM do GBC…**. O TouEmu grava cada caminho em `~/.emulador/config.properties`. O binário de GBA deve ter 16.384 bytes e o de GBC, 2.304 bytes. Se o arquivo estiver ausente ou for inválido, o rodapé informa a causa e o console usa a inicialização direta. O NES dispensa BIOS.

Consulte [BIOS](docs/BIOS.md) para nomes, ordem de busca, seleção de ZIPs e mensagens exatas.

## Abrir jogos e ajustar a imagem

Abra **Arquivo → Abrir ROM…** (`Ctrl+O`). Um ZIP com uma única ROM compatível abre diretamente. Com várias ROMs, o TouEmu pede que você escolha uma entrada. A entrada escolhida é lida em memória e tem limite de 64 MiB descompactados. Também é possível passar um caminho pela linha de comando.

```bash
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar "/caminho/Meu jogo.zip"
```

O rodapé mostra o console, o nome da ROM, os FPS quando há emulação em execução e o estado da BIOS. Em **Tela**, escolha escala de 1× a 6×, filtro **Pixel perfeito** ou **Suavizado** e ligue ou desligue **Scanlines**. Em **Emulação**, use **Pausar** e **Resetar**. Os caminhos para saves e save states já estão definidos, com leitura e gravação ainda pendentes. Consulte [Formatos](docs/FORMATOS.md).

## Áudio

Com um jogo aberto, use **Áudio** para ajustar volume, mudo, canais e taxa de amostragem. A taxa padrão é **48.000 Hz** e a alternativa é **44.100 Hz**. **Canais** mostra os geradores de som do console atual. As escolhas valem enquanto a janela estiver aberta.

## Controles

| Ação | Teclado | Gamepad padrão |
| --- | --- | --- |
| Direções | Setas | Direcional |
| A / B | Z / X | A / B |
| L / R | A / S | Ombros esquerdo / direito |
| Start / Select | Enter / Backspace | Start / Back |

Abra **Controles → Configurar e testar…** para remapear botões e ver as ações pressionadas. **Salvar** atualiza `~/.emulador/controles.properties`. Consulte [Entrada](docs/ENTRADA.md) para o mapeamento de controles genéricos e o teste de detecção.

## Desenvolvimento

- [Arquitetura e integração de consoles](docs/ARQUITETURA.md)
- [GitHub Actions e publicação](docs/GITHUB-ACTIONS.md)
- [Histórico reconstruído](docs/CHANGELOG.md)
- [Estado do projeto e verificações](docs/ESTADO-DO-PROJETO.md)

O TouEmu e o binjnes usam licença MIT. O núcleo mGBA usa MPL 2.0. A fonte Pixelify Sans incluída usa SIL Open Font License 1.1. [Licença do TouEmu](LICENSE) · [Código-fonte do mGBA 0.10.5](https://github.com/mgba-emu/mgba/tree/0.10.5) · [Código-fonte do binjnes](https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd) · [Licença da fonte](ui/src/main/resources/org/example/touemu/ui/font/OFL.txt)
