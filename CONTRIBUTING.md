# Como Contribuir com o TouEmu

Obrigado pelo interesse em contribuir com o **TouEmu**! Este documento reúne as regras de licença, procedência de código e validação exigidas para qualquer pull request.

---

## 1. Licença das contribuições (MIT)

- Todo código próprio e toda documentação enviados ao TouEmu entram sob a **[Licença MIT](LICENSE)** (`SPDX-License-Identifier: MIT`).
- Ao abrir um Pull Request, você declara que é autor da contribuição (ou possui direito legal de submetê-la sob licença MIT) e concorda que ela seja distribuída sob os termos do arquivo [LICENSE](LICENSE).
- Todo arquivo-fonte novo próprio deve iniciar com o cabeçalho SPDX adequado (`// SPDX-License-Identifier: MIT`, `/* SPDX-License-Identifier: MIT */` ou `# SPDX-License-Identifier: MIT`), verificado automaticamente por `python3 tools/spdx-header.py --check`.

---

## 2. Regra estrita de procedência e fontes de código

Para manter o código próprio do TouEmu 100% compatível com a Licença MIT (ver política completa em [AGENTS.md](AGENTS.md), [docs/FONTES-E-INSPIRACOES.md](docs/FONTES-E-INSPIRACOES.md) e [docs/CODIGO-DE-TERCEIROS.md](docs/CODIGO-DE-TERCEIROS.md)):

- **Permitido ler e adaptar código:** apenas projetos sob **MIT**, **BSD-2-Clause**, **BSD-3-Clause**, **ISC**, **zlib**, **Unlicense**, **CC0** ou **domínio público**. **Apache-2.0** requer aprovação prévia do mantenedor (`SilvioSFS`) e os arquivos derivados permanecem sob **Apache-2.0** (preservando licença e `NOTICE`). **MPL-2.0** não é aceita para código novo (somente o `mGBA` existente como biblioteca separada).
- **Estritamente proibido ler ou usar código-fonte** de projetos sob **GPL**, **LGPL**, **AGPL**, **CC BY-NC**, licenças proprietárias, *"source available"* ou **sem licença explícita**.
- Para técnicas de hardware presentes nesses ecossistemas, use **exclusivamente documentação técnica pública** (**YAGCD**, **GBATEK**, **3dbrew**, **n64brew**, **Pan Docs**, **NESdev**, **psx-spx**, manuais de CPU/GPU e especificações abertas) e escreva a implementação do zero (sala limpa).
- **Trechos copiados ou adaptados de forma substancial** (mesmo de licenças permitidas) exigem aprovação prévia de `SilvioSFS`, cabeçalho com origem/URL/commit/licença/copyright, texto da licença em [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md) e registro em [docs/CODIGO-DE-TERCEIROS.md](docs/CODIGO-DE-TERCEIROS.md).
- **Novas dependências externas** (Maven, Gradle ou CMake) passam pelo gate automático `tools/check-licenses.py` no CI.
- **Nunca inclua no Git:** ROMs, ISOs, BIOS, firmwares proprietários, chaves criptográficas (`aes_keys.txt`, `boot9.bin`, `IPL.bin`, etc.), saves/save states nem instaladores/binários do Vulkan SDK.

---

## 3. Fluxo de desenvolvimento e validação local

Antes de enviar seu Pull Request, execute localmente:

```bash
# 1. Compilar e rodar todos os testes (sem `mvn clean` no módulo core se já tiver _deps em cache)
mvn -pl ui -am -Djava.awt.headless=true verify

# 2. Verificar cabeçalhos SPDX-License-Identifier: MIT nos arquivos próprios
python3 tools/spdx-header.py --check

# 3. Auditar licenças Maven, Gradle e nativas
python3 tools/check-licenses.py --maven --gradle --native

# 4. Rodar testes unitários das ferramentas
python3 -m unittest discover -s tools -p "test_*.py" -v
python3 -m unittest discover -s .github/scripts -p "test_*.py" -v
```

- Use mensagens de commit em português seguindo **Conventional Commits** (`feat:`, `fix:`, `perf:`, `docs:`, `refactor:`, `test:`, `chore:`).
- Se integrar um novo console ou fizer otimização estrutural, atualize [docs/FONTES-E-INSPIRACOES.md](docs/FONTES-E-INSPIRACOES.md), [docs/ESTADO-DO-PROJETO.md](docs/ESTADO-DO-PROJETO.md) e [docs/CHANGELOG.md](docs/CHANGELOG.md), registrando honestamente o que foi verificado e o que não pôde ser testado.

---

## 4. Lista de verificação de origem (Origin Checklist)

Todo Pull Request deve confirmar:

- [ ] Todo o código adicionado/modificado foi escrito do zero por mim ou veio de fonte permissiva explicitamente permitida e registrada.
- [ ] Nenhum trecho, tabela copyleft ou tradução de código veio de projetos sob GPL, LGPL, AGPL, CC BY-NC, proprietários ou sem licença.
- [ ] Todos os arquivos-fonte próprios novos trazem o cabeçalho `SPDX-License-Identifier: MIT` (`python3 tools/spdx-header.py --check` aprovado).
- [ ] Se adicionei dependência ou ativo de terceiro, atualizei `THIRD-PARTY-NOTICES.md` (raiz e cópia Android), `docs/ATIVOS.md` / `docs/AUDITORIA-DE-LICENCAS.md` e `python3 tools/check-licenses.py` passou sem falhas.
- [ ] Não incluí ROMs, BIOS, chaves, saves, save states nem binários grandes / SDK Vulkan.
- [ ] Os testes unitários relevantes passaram e não há regressões de precisão.
