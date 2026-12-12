# Multiplayer online experimental

O TouEmu abre uma sala para dois jogadores por TCP. O anfitrião joga como jogador 1 e quem entra joga como jogador 2. Os dois lados precisam ter os próprios cartuchos. A conexão troca a identificação da partida, as entradas e as verificações de estado.

## Criar ou entrar

1. No **NES**, abra a mesma ROM nos dois computadores. Para **GBA ou GB/GBC**, abra o primeiro cartucho e use **Emulação → Multiplayer local → Abrir segundo cartucho…** em cada computador. Carregue os dois cartuchos na mesma ordem, esquerda e direita.
2. No anfitrião, abra **Emulação → Netplay experimental → Criar sala…**. Escolha a porta TCP e o atraso de entrada. O padrão é porta **27886** e atraso de **3 quadros**. O atraso da sala pode ir de 0 a 12 quadros.
3. No convidado, escolha **Entrar por IP…** e informe o endereço do anfitrião e a mesma porta. Em duas instâncias no mesmo computador, use `127.0.0.1`. Em computadores diferentes, a porta TCP do anfitrião precisa estar acessível ao convidado. O TouEmu conecta diretamente, sem servidor de relay.
4. Confira o jogador e o atraso no rodapé. No NES, entre no modo para dois jogadores. Em GBA ou GB/GBC, cada pessoa controla seu lado e os jogos usam o cabo link na tela dividida. **Sair da sala** retorna ao jogo local que estava aberto. **Cancelar conexão** encerra uma sala em espera.

## Sincronização e compatibilidade

A sala compara a versão do TouEmu, a revisão do protocolo, sistema, arquitetura, SHA-256 dos cartuchos e a assinatura do estado inicial. Quando o cartucho vem de um ZIP, o hash usa os bytes do cartucho escolhido. Qualquer divergência na abertura produz uma mensagem e a partida é recusada.

Os núcleos iniciam do zero para a partida online. No GBA e GB/GBC, ambos os lados simulam as duas instâncias do cabo link. Elas usam inicialização direta e relógio do cartucho fixo. O GBA apresenta o calendário local do sistema via RTC. A sala compara o calendário nativo na data fixada e recusa o link se houver diferença de fuso naquele calendário.

Cada lado aguarda as entradas do quadro correspondente. O atraso adiciona quadros neutros na inicialização e mantém uma pequena fila de entradas. A cada 60 quadros, o TouEmu compara assinaturas da emulação. No cabo link, essa comparação inclui os estados nativos e dados do agendamento serial. Se as assinaturas divergirem, a janela mostra o quadro da divergência e interrompe a partida. Os testes cobrem determinismo para cartuchos sintéticos. A comparação periódica detecta divergências no estado examinado e a compatibilidade de jogos comerciais depende de testes adicionais.

## Limitações verificadas

- A partida usa sincronização de entradas com atraso. Rollback continua pendente. O NES já consegue capturar estados, mas uma implementação de rollback teria de reexecutar quadros e tratar os que já foram apresentados, inclusive áudio. O cabo link exigiria também restauração conjunta das duas instâncias e do agendamento serial.
- Pausa, reset, rebobinagem, estado rápido e alteração de velocidade ficam disponíveis na sessão local. Na sala, o ritmo e a configuração nativa de áudio são fixos. Volume e mudo locais podem ser ajustados. No link, ouve-se o cartucho da esquerda.
- A sala aceita uma conexão direta por vez. Ela carece de autenticação, criptografia, descoberta de salas e travessia automática de NAT.
- O loopback TCP foi testado no Linux com cartuchos sintéticos de NES, GBA e GB/GBC. Internet pública, Windows e jogos comerciais estão **não verificados**. [Estado do projeto](ESTADO-DO-PROJETO.md)

## Multiplayer local experimental de DS e N64

- **DS.** Na janela experimental, abra **Sessão → Conectar segundo DS…**, escolha um arquivo `.nds` e clique em **Executar**. O segundo console usa o perfil do jogador 2. As duas instâncias do ARM7 trocam quadros sem criptografia pelos buffers Wi-Fi no mesmo processo. O teste confirma o transporte de quadros. Pareamento, beacons, comandos de multiplayer dos jogos e acesso à rede real estão pendentes.
- **N64.** Em **Sessão → Atribuir controles…**, marque **Conectado** para cada porta em uso. Escolha um controle físico distinto ou teclado por jogador. O gamepad padrão usa o analógico esquerdo, o gatilho esquerdo para Z e o analógico direito para os botões C. Para vibração, escolha **RUMBLE_PAK** na porta correspondente. A vibração em um dispositivo físico está **não verificada**.

As salas TCP atuais atendem NES, GBA e GB/GBC. O netplay de DS e N64 depende de execução determinística por quadro e de snapshots com o estado completo dos dois núcleos.
