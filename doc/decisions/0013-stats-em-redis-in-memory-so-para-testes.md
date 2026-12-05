# 0013. Stats em Redis na produção; in-memory só para testes

- **Status:** Aceita
- **Data:** 2026-12-05

## Contexto
O histórico da conta ([0006](0006-estado-e-aprendizado-de-confianca.md)) estava só em memória: some no restart, cada
instância enxerga só o que ela processou (o fraudador pode espalhar tentativas entre instâncias) e o `synchronized` não
protege entre processos. O fraud também vai virar microsserviço ([0002](0002-contrato-fraudgateway-e-fallback.md)), então o
estado não pode morar no processo.

## Decisão
- A porta continua `StatsRepository` (`load`, `record`). Duas implementações:
  `InMemoryStatsRepository` (testes unitários e execução local sem Redis) e `RedisStatsRepository` (**produção** e testes
  de integração).
- Por origem, 4 chaves: `events` (ZSET: id da tentativa → horário em millis), `data` (HASH: id → `valor|beneficiário`),
  `payees` (SET de beneficiários aprovados) e `profile` (HASH: `count`, `sumCents`, `loc`, `locAt`). O nome leva `{origin}`
  entre chaves (mesmo slot no Redis Cluster).
- `load` e `record` são **um script Lua cada**, atômicos. O `record` sai sem fazer nada se o id já existe (idempotência da 0006
  vale também entre instâncias); o `load` apara eventos fora da janela de 24 h.
- A regra da 0006 não muda: toda tentativa entra na velocity; só `APPROVE` grava `payees`, `count`, `sumCents` e localização.
- Soma de aprovados em **centavos inteiros** (`HINCRBY`), nunca em ponto flutuante ([0007](0007-dinheiro-com-bigdecimal.md)).
- TTL: `events`/`data` 25 h (janela + folga); `payees`/`profile` 7 dias, renovado a cada aprovação.

## Consequências
**Boas:** histórico compartilhado entre instâncias e sobrevive a restart; retry e requisições concorrentes com o mesmo id
contam uma vez só; memória limitada (poda a cada chamada + TTL); cerca de 1–2 ms por `load` em ambiente local.
**Custos e riscos:** nova dependência de infraestrutura no caminho do antifraude; o Lua é código em string (só o teste com
Redis real o valida); o `load` também escreve; horário dos eventos com precisão de milissegundos (o in-memory guarda
microssegundos); perfil expira após 7 dias sem aprovação (a conta volta a parecer nova); Redis fora do ar hoje propaga
exceção, e `null` do script vira `Stats` vazio (fail-open), política ainda não decidida.

## Alternativas descartadas
- **Manter só in-memory:** pelos motivos do contexto.
- **SQL:** uma escrita e uma leitura por tentativa não cabem nos 50 ms nem no banco do ledger.
- **Redis com comandos soltos (sem Lua):** abre janela de corrida entre "já existe esse id?" e "grave".
- **`HINCRBYFLOAT` para a soma:** perde precisão com dinheiro.

## Quando revisitar
- Ao decidir **quando chamar o `record`**: hoje é antes do ledger, então uma transferência aprovada pelo antifraude e
  rejeitada depois (ex.: `insufficient_funds`) já entrou na média e no perfil. Opção: separar velocity (na avaliação) de
  aprendizado (após o ledger confirmar).
- Ao definir a política de falha do Redis (fail-open ou fail-closed).
- Ao extrair o fraud como microsserviço, ou se o TTL de 7 dias gerar muitos falsos "destinatário novo".