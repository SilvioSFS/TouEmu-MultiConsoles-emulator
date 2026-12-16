# Multiplayer local e online

| Console | No mesmo computador | Pela rede |
| --- | --- | --- |
| NES | Dois jogadores | Sala TCP experimental |
| GBA e GB/GBC | Dois cartuchos via cabo link | Sala TCP experimental com link simulado nos dois computadores |
| DS | Duas instâncias na mesma janela com comunicação local parcial | Indisponível |
| N64 | Até quatro portas de controle na mesma sessão | Dois jogadores, sala TCP experimental |

O multiplayer é exclusivo do desktop. No Android, o TouEmu oferece uma sessão individual. [Configurar DS e N64 no desktop](#multiplayer-local-experimental-de-ds-e-n64)

## Multiplayer online experimental

O TouEmu abre uma sala para dois jogadores por TCP. O anfitrião joga como jogador 1 e quem entra joga como jogador 2. Os dois lados precisam ter os próprios cartuchos. A conexão troca a identificação da partida, as entradas e as verificações de estado.

### Criar ou entrar

1. No **NES** e **N64**, abra a mesma ROM nos dois computadores. Para **GBA ou GB/GBC**, abra o primeiro cartucho e use **Emulação → Multiplayer local → Abrir segundo cartucho…** em cada computador. Carregue os dois cartuchos na mesma ordem, esquerda e direita.
2. No anfitrião, abra **Emulação → Netplay experimental → Criar sala…**. Escolha a porta TCP e o atraso de entrada. O padrão é porta **27886** e atraso de **3 quadros**. O atraso da sala pode ir de 0 a 12 quadros.
3. No convidado, escolha **Entrar por IP…** e informe o endereço do anfitrião e a mesma porta. Em duas instâncias no mesmo computador, use `127.0.0.1`. Em computadores diferentes, a porta TCP do anfitrião precisa estar acessível ao convidado. O TouEmu conecta diretamente, sem servidor de relay.
4. Confira o jogador e o atraso no rodapé. No NES, entre no modo para dois jogadores. Em GBA ou GB/GBC, cada pessoa controla seu lado e os jogos usam o cabo link na tela dividida. No N64, o anfitrião controla a porta 1 e o convidado a porta 2. **Sair da sala** retorna ao jogo local que estava aberto. **Cancelar conexão** encerra uma sala em espera.

### Sincronização e compatibilidade

A sala compara a versão do TouEmu, a revisão do protocolo, sistema, arquitetura, SHA-256 dos cartuchos e a assinatura do estado inicial. Quando o cartucho vem de um ZIP, o hash usa os bytes do cartucho escolhido. Qualquer divergência na abertura produz uma mensagem e a partida é recusada.

Os núcleos iniciam do zero para a partida online. No GBA e GB/GBC, ambos os lados simulam as duas instâncias do cabo link. Elas usam inicialização direta e relógio do cartucho fixo. O GBA apresenta o calendário local do sistema via RTC. A sala compara o calendário nativo na data fixada e recusa o link se houver diferença de fuso naquele calendário.

Cada lado aguarda as entradas do quadro correspondente. O atraso adiciona quadros neutros na inicialização e mantém uma pequena fila de entradas. A cada 60 quadros, o TouEmu compara assinaturas da emulação. No cabo link, essa comparação inclui os estados nativos e dados do agendamento serial. No N64, compara a imagem e os dados de bateria, pois a captura integral do estado do núcleo ainda não existe. Se as assinaturas divergirem, a janela mostra o quadro da divergência e interrompe a partida. Os testes cobrem determinismo para cartuchos sintéticos; jogos comerciais e internet pública não foram verificados.

### Limitações verificadas

- A partida usa sincronização de entradas com atraso. Rollback continua pendente. O NES já consegue capturar estados, mas uma implementação de rollback teria de reexecutar quadros e tratar os que já foram apresentados, inclusive áudio. O cabo link exigiria também restauração conjunta das duas instâncias e do agendamento serial.
- Pausa, reset, rebobinagem, estado rápido e alteração de velocidade ficam disponíveis na sessão local. Na sala, o ritmo e a configuração nativa de áudio são fixos. Volume e mudo locais podem ser ajustados. No link, ouve-se o cartucho da esquerda.
- A sala aceita uma conexão direta por vez. Ela carece de autenticação, criptografia, descoberta de salas e travessia automática de NAT.
- No N64, sticks e botões chegam como entradas de quadro. Não há rollback, e a comparação visual/save pode deixar passar uma divergência interna ainda invisível. Ao sair, os dados de bateria online substituem os da cópia local; evite editar o mesmo Controller Pak nos dois computadores.
- O netplay de DS está indisponível. O loopback TCP passou no Linux com cartuchos sintéticos de NES, GBA, GB/GBC e N64. Internet pública, Windows e jogos comerciais estão **não verificados**. [Estado do projeto](ESTADO-DO-PROJETO.md)

## Multiplayer local experimental de DS e N64

### DS com duas instâncias

1. Configure os [perfis dos jogadores 1 e 2](ENTRADA.md#controles-de-ds-e-n64). Marque **Preferências → Modo desenvolvedor do DS** para acessar a prévia com duas instâncias. Abra o primeiro cartucho pelo menu **Arquivo**. Ele pode estar em ZIP.
2. Na prévia, selecione **Sessão → Conectar segundo DS…** e escolha um arquivo `.nds` solto. A segunda instância aparece à direita, com as telas empilhadas. Para o toque nela, clique ou arraste na tela inferior.
3. Abra **Sessão → Atribuir controles…**, escolha os dispositivos e clique em **Executar**. O mesmo comando avança os dois consoles. Use **Sessão → Desconectar segundo DS** para encerrar a segunda instância.

Somente o primeiro DS fornece o áudio, as capturas e o [save em disco](FORMATOS.md#saves-de-ds-e-n64). Ao desconectar o segundo, os dados de bateria dele são descartados.

A simulação [DsWireless](../nds/src/main/java/org/example/touemu/nds/DsWireless.java) transfere quadros sem criptografia entre os buffers Wi-Fi dos dois ARM7 no mesmo processo. Os testes confirmaram a transferência e a sinalização de interrupção. Busca de partidas, pareamento, anúncios de rede, comandos de multiplayer dos jogos e temporização do rádio continuam pendentes. Abrir duas telas não confirma uma partida entre jogos comerciais.

### N64 com até quatro jogadores

1. Abra **Emulação → Multiplayer local → Atribuir controles…**. Na prévia de desenvolvedor, use **Sessão → Atribuir controles…**. Apenas a porta 1 começa conectada por padrão. Marque **Conectado** para cada jogador adicional.
2. Escolha um gamepad diferente por jogador ou **Somente teclado** com teclas distintas. **Automático + teclado** usa um controle disponível. Se conectar dois controles iguais, confira a identificação de cada um na lista.
3. Selecione **NONE** para jogar sem acessório, **CONTROLLER_PAK** para memória ou **RUMBLE_PAK** para vibração. Cada porta aceita um acessório por vez. Confirme e volte ao jogo.

A conexão e o acessório de cada porta ficam em `~/.emulador/desktop.properties`. A atribuição do dispositivo físico vale para a sessão atual. Os dados dos quatro Controller Paks ficam no save de cada ROM. Os testes exercitaram as quatro portas, a leitura e escrita do Pak e o sinal do motor. Vibração física e partidas com quatro jogadores em jogos comerciais estão **não verificadas**.

### Limites do netplay

DS e N64 avançam por quadros na janela principal. Ainda falta validar o determinismo da execução. A integração com as salas TCP depende de execução determinística por quadro e do estado completo dos núcleos para verificação de sincronismo. O suporte online segue pendente nos dois. [Estado atual e testes](ESTADO-DO-PROJETO.md#como-validar-a-parte-3-fase-8)
