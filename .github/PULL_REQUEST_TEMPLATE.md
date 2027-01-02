## Resumo das alterações

<!-- Descreva o que foi alterado e por quê. -->

## Tipo de mudança

- [ ] Correção (`fix`)
- [ ] Novo recurso (`feat`)
- [ ] Desempenho (`perf`)
- [ ] Documentação (`docs`)
- [ ] Refatoração / testes / CI (`refactor`, `test`, `chore`, `ci`)

## Como foi testado

<!-- Informe os comandos executados e marque explicitamente o que NÃO pôde ser testado localmente (ex.: Windows, Android real, hardware específico). -->

- [ ] `mvn -pl ui -am -Djava.awt.headless=true verify`
- [ ] `python3 tools/spdx-header.py --check`
- [ ] `python3 tools/check-licenses.py --maven --gradle --native`
- [ ] `python3 -m unittest discover -s tools -p "test_*.py" -v`

## Lista de verificação de origem e licenças (obrigatória)

> Ao enviar este Pull Request, concordo que minha contribuição entra sob a **Licença MIT** (`LICENSE`). Consulte `CONTRIBUTING.md`.

- [ ] Todo o código próprio neste PR foi escrito do zero (implementação limpa) ou veio de fonte permissiva explicitamente permitida.
- [ ] **Não** copiei, adaptei nem traduzi código de projetos sob GPL, LGPL, AGPL, CC BY-NC, proprietários, *source available* ou sem licença.
- [ ] Quaisquer técnicas baseadas em especificações públicas (GBATEK, YAGCD, 3dbrew, n64brew, Pan Docs, NESdev, etc.) foram registradas em `docs/FONTES-E-INSPIRACOES.md`.
- [ ] Todos os novos arquivos-fonte próprios possuem o cabeçalho `SPDX-License-Identifier: MIT`.
- [ ] Nenhuma nova dependência incompatível foi adicionada (ou, caso aplicável, `THIRD-PARTY-NOTICES.md` e `docs/ATIVOS.md` foram atualizados).
- [ ] Este PR **não** contém ROMs, BIOS, chaves criptográficas, firmwares proprietários, saves, save states nem binários do Vulkan SDK.
