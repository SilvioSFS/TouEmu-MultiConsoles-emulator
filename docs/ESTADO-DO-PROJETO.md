# Estado do projeto

Levantamento de 9 de dezembro de 2026, atualizado ao fim da etapa 1. A coluna de evidência distingue os testes locais da leitura de código. Compatibilidade com outros títulos e sistemas depende de testes adicionais.

| Recurso | GBA | GB/GBC | NES | Evidência |
| --- | --- | --- | --- | --- |
| Abrir e validar ROM solta | Funcionando | Funcionando | Funcionando | FireRed no GBA e cartuchos sintéticos para GBC e NES em testes Linux. `RomLoader` verifica extensão e cabeçalho |
| Abrir ROM em ZIP | Funcionando | Funcionando | Funcionando | FireRed em ZIP verificado anteriormente no Linux. Nesta etapa, a janela executou o cartucho sintético de NES em um ZIP. GB/GBC usa o fluxo comum de `RomLoader` |
| Lista de escolha para ZIP com várias ROMs | Funcionando | Funcionando | Funcionando | Fluxo comum confirmado por leitura de `EmulatorWindow` e `RomLoader` |
| Configurar e executar a BIOS ou boot ROM | Funcionando | Funcionando | Não se aplica | Reset em `0x00000000` verificado para GBA e GBC. O NES usa `BootRom.notRequired()` |
| Inicializar a CPU pelo cartucho sem BIOS | Funcionando | Funcionando | Funcionando | Inicialização direta exercitada nos três consoles com cartuchos sintéticos. O teste de NES executa instruções 6502 que configuram o vídeo e a APU |
| Executar quadros e desenhar o jogo | Funcionando | Funcionando | Parcial | GBA/GBC foram testados anteriormente com firmware e inicialização direta. Para NES, a CPU, a PPU e a APU rodaram com um cartucho NROM sintético. A cobertura de outros mapeadores ainda precisa de testes |
| Tela retrô, moldura, escala, filtros e scanlines | Funcionando | Funcionando | Funcionando | Validados na janela em testes anteriores. Nesta etapa o NES forneceu imagem gerada pela PPU ao componente de vídeo |
| Rodapé com console, nome da ROM, BIOS e FPS | Funcionando | Funcionando | Funcionando | O teste da janela observou o indicador de FPS ativo nos três consoles |
| Teclado configurável e integração com o jogo | Funcionando | Funcionando | Parcial | `InputController` entrega os botões ao mGBA e à primeira porta do binjnes. A resposta a teclas em jogos de NES ainda não foi verificada |
| Gamepad físico, conexão e remapeamento | Não verificado | Não verificado | Não verificado | Implementação GLFW e diálogo presentes. Teste com dispositivos físicos pendente |
| PCM e controle por canal | Funcionando | Funcionando | Funcionando | Testes isolaram os seis canais do GBA, os quatro do GBC e os cinco do NES, e mediram a contagem de amostras a 44.100 e 48.000 Hz |
| Menu e saída Java Sound | Parcial | Parcial | Parcial | PCM capturado por uma saída ALSA virtual no Linux. A janela foi testada com volume, mudo, canais, troca de taxa, pausa, retomada e reset |
| Audição em dispositivo físico, estalos e atraso perceptível | Não verificado | Não verificado | Não verificado | O dispositivo virtual comprova a entrega do PCM. A audição, a latência com hardware real e o comportamento no Windows continuam pendentes |
| Cálculo de caminho de `.sav` e de estado | Funcionando | Funcionando | Funcionando | Funções de `SaveStorage` usam o nome do cartucho, inclusive de entradas ZIP |
| Leitura e gravação persistentes de `.sav` e save states | Não implementado | Não implementado | Não implementado | Nenhuma sessão ou menu chama uma implementação de `SaveStorage` |
| Histórico de jogos recentes | Não implementado | Não implementado | Não implementado | `RomImage` mantém a origem durante a sessão. Não há histórico persistente ou menu de recentes |

## Build executado

**`clean verify` passou nos cinco módulos, com sete testes e zero falhas**. A verificação rodou em cópia temporária, no Linux x86-64, com Maven 3.8.7, CMake 3.28.3 e JDK 27.0.1.0.3 compilando para Java 17. O teste da janela usou Xvfb e ALSA virtual. O JAR montado contém as bibliotecas nativas e as licenças dos dois núcleos. Os cartuchos sintéticos são gerados em diretórios temporários durante os testes.

```bash
mvn -B -ntp clean verify
java -jar ui/target/ui-0.1.0-jar-with-dependencies.jar
```

| Recurso compartilhado | Estado | Evidência |
| --- | --- | --- |
| Build Maven e bibliotecas nativas no Linux x86-64 | Funcionando | `clean verify` gerou as classes, `libtouemu_mgba.so`, `libtouemu_nes.so` e o JAR com dependências |
| Pacote `.deb` | Funcionando na validação anterior | `dpkg-deb` confirmou pacote `touemu`, versão `0.1.0-1` e arquitetura `amd64`. O lançador do pacote extraído respondeu a `--help`. O pacote com áudio está **não verificado** |
| Pacote `.exe`, assistente e atalhos | Não verificado | Perfil Maven e argumentos do `jpackage` presentes. Resta compilar e instalar no Windows |
| Publicação automática pelo GitHub | Não implementado na raiz Git consultada | O workflow de referência está na pasta pai. Disponibilidade de Releases e políticas do remoto não verificadas |
| Exclusão de arquivos locais e de build no Git | Parcial | O `.gitignore` está na pasta pai. O levantamento da etapa 0 contou quatro arquivos de BIOS e 3.016 entradas em `target/` no índice da raiz Maven |

Para validar o áudio em hardware, abra um jogo próprio de cada console com música e efeitos. Alterne volume, mudo, canais e taxa em **Áudio**. Pause, retome e resete durante a reprodução. Observe se o som acompanha as ações e se surgem estalos ou interrupções durante alguns minutos de jogo. Para compilar com os fontes já baixados, use as opções locais descritas em [Instaladores](INSTALADORES.md#build-com-código-fonte-local).

O suporte de NES permanece **parcial**. O binjnes rejeita mapeadores fora da sua cobertura e a ponte rejeita tamanhos NES 2.0 codificados por expoente. Os interruptores de canal do NES cobrem os cinco geradores da APU. **Mudo** também silencia áudio de expansão de cartucho. A compatibilidade de jogos comerciais de NES, a compilação no Windows e o áudio em hardware real permanecem **não verificados** nesta etapa.

## Inconsistências e pontos a confirmar

- **Histórico e layout Git.** A mensagem de `737ceb9` menciona correção da tela preta, `.gitignore` e workflow. Na revisão há `BlankVideo` nos três consoles e os dois arquivos de configuração estão fora da árvore Git do projeto.
- **Arquivos rastreados.** O índice contém `BIOS/gba_bios.bin`, `BIOS/gba_bios.zip`, `BIOS/GBC Bios (gbc_bios.bin).zip` e `BIOS/SNES Bios.zip`. O Maven prepara os pacotes com o JAR da aplicação. A ausência desses arquivos no instalador é independente da presença deles no Git.

### Perguntas a confirmar

- **Qual raiz deve ser usada para publicar o projeto?** A raiz do Maven e a pasta pai com o workflow estão separadas e há um repositório extra em `TouEmu/`.
- **O GitHub remoto tem Actions habilitado, permissões de release e tags publicadas?** A validação local não consultou as configurações da conta ou do repositório remoto.
- **O build com Temurin 21 e a instalação do `.exe` passam em Windows?** Falta executar o fluxo do WiX e verificar os atalhos e o núcleo nativo no sistema de destino.
- **Quais dispositivos e títulos são compatíveis?** Falta testar gamepads físicos, áudio com dispositivos reais, outros títulos dos três consoles e as arquiteturas além do Linux x86-64.
