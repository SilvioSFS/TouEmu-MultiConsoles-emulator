# Registro de Código de Terceiros Adaptado no TouEmu

Atualizado em **1 de janeiro de 2027** (TouEmu `1.0.0`, `Copyright (c) 2026 SilvioSFS`).

Este documento registra **todo trecho ou arquivo de código-fonte de terceiros copiado ou adaptado de forma substancial** dentro dos módulos próprios do TouEmu, conforme a política definida em [AGENTS.md](../AGENTS.md) e [FONTES-E-INSPIRACOES.md](FONTES-E-INSPIRACOES.md).

> **Bibliotecas externas e núcleos nativos separados** (como `mGBA 0.10.5`, `blip_buf`, `inih`, `binjnes`, `LWJGL` e `Jackson Core`) são compilados/empacotados separadamente e estão documentados em [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md) e [AUDITORIA-DE-LICENCAS.md](AUDITORIA-DE-LICENCAS.md).

---

## 1. Quando registrar aqui (obrigatório)

Qualquer trecho copiado ou adaptado de forma substancial exige **todas as 4 etapas** antes do merge:

1. **Aprovação prévia explícita** do mantenedor (`SilvioSFS`).
2. **Licença permitida:**
   - **MIT**, **BSD-2-Clause**, **BSD-3-Clause**, **ISC**, **zlib**, **Unlicense**, **CC0** ou **domínio público**;
   - **Apache-2.0** (somente com aprovação prévia; o arquivo derivado permanece sob **Apache-2.0** mantendo a licença e o `NOTICE`);
   - **Nunca** `GPL`, `LGPL`, `AGPL`, `MPL-2.0` (para código novo), `CC BY-NC`, proprietário, *"source available"* ou sem licença.
3. **Cabeçalho de procedência** no topo do arquivo (modelo na Seção 3 abaixo) contendo origem, URL, commit/tag exato, licença SPDX e copyright.
4. **Texto integral da licença** adicionado em [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md) (raiz e `android/app/src/main/assets/licenses/THIRD-PARTY-NOTICES.md`) **e** registro na tabela da Seção 2 abaixo.

---

## 2. Trechos de Terceiros Atualmente no Código Próprio

Conforme verificado integralmente em [AUDITORIA-DE-PROCEDENCIA.md](AUDITORIA-DE-PROCEDENCIA.md) (varredura de todos os **305** arquivos-fonte próprios do TouEmu):

| Arquivo no TouEmu | Origem / Projeto | URL e Commit/Tag | Licença (SPDX) | Copyright | Aprovado por | Observações |
| --- | --- | --- | --- | --- | --- | --- |
| *(nenhum no momento)* | — | — | — | — | — | **0 trechos copiados ou adaptados de terceiros** no código próprio; 100% do código próprio é implementação original sob Licença MIT. |

---

## 3. Modelo de Cabeçalho Obrigatório (para usos futuros aprovados)

Caso `SilvioSFS` aprove a inclusão ou adaptação substancial de algum trecho sob licença permitida (ex.: MIT/BSD/zlib ou Apache-2.0), o arquivo deve carregar o cabeçalho completo no topo:

```java
// SPDX-License-Identifier: MIT
// Trecho adaptado de: <Nome do Projeto> (<arquivo original>)
// URL: https://github.com/<org>/<repo>
// Commit/Tag: <hash completo do commit ou tag>
// Licença original: <SPDX, ex.: BSD-3-Clause ou Apache-2.0>
// Copyright original: Copyright (c) <ano> <Titular>
// Aprovação do mantenedor (SilvioSFS): <data / referência de issue ou PR>
```

*(Para arquivos derivados de código **Apache-2.0**, o `SPDX-License-Identifier` do arquivo deve permanecer `Apache-2.0`, acompanhado do texto da licença e do `NOTICE` original em [THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md).)*
