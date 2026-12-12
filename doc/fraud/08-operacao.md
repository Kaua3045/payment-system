# Operação

## Propriedades

```properties
fraud.model.path=/etc/app/fraud/model.tree
fraud.blocklist.path=/etc/app/fraud/blocklist.txt     # sem esta propriedade a blocklist fica vazia, em memória
fraud.blocklist.refresh-seconds=30
fraud.threshold.review=0.30
fraud.threshold.deny=0.80
fraud.limit.amount=5000.00
fraud.limit.night=1000.00
fraud.velocity.max-per-minute=3
fraud.velocity.boost=2.0
fraud.travel.max-speed-kmh=900
fraud.travel.boost=3.0
fraud.fail-open-below=200.00
```
(No IDE, o caminho do modelo pode ser relativo à pasta de trabalho, ex.: `./src/main/resources/fraud/dev-model.tree`.)

## Códigos de motivo (`reasons`)

| Código | Significado | Origem |
|---|---|---|
| `BLOCKLIST_ORIGIN` / `_DESTINATION` / `_INSTRUMENT` / `_DEVICE` | a conta, o instrumento (chave Pix, cartão) ou o aparelho está na blocklist | regra dura |
| `AMOUNT_LIMIT` | valor acima do limite | regra dura |
| `NIGHT_LIMIT` | acima do limite noturno | regra dura |
| `VELOCITY_1M` | rajada de tentativas no último minuto | boost |
| `IMPOSSIBLE_TRAVEL` | deslocamento rápido demais | boost |
| `FALLBACK:<etapa>:<Exceção>` | a etapa falhou e aplicou a política de falha | falha |
| `UNSUPPORTED_CHANNEL:<canal>` | o canal não tem pipeline | configuração |

Os motivos são **internos**: nunca saem na API ([decisão 0001](../decisions/0001-fraude-antes-de-qualquer-efeito.md)).

## Runbook

### Bloquear uma conta, chave Pix, cartão ou aparelho (Não implementado o arquivo ainda)
Edite o arquivo da blocklist (uma chave `tipo:valor` por linha; `#` comenta). Vale em até `refresh-seconds`. **Grave em um
arquivo temporário e renomeie por cima**, para a leitura nunca pegar o arquivo pela metade. Se o arquivo ficar inválido, a
lista **anterior é mantida** e o erro aparece no log (com o número da linha). Um `acc-123` (sem os dois-pontos) recusa o
arquivo inteiro, de propósito.
```
# contas, chaves Pix, cartões e aparelhos bloqueados
acc:conta-laranja-123
key:golpista@email.com
card:tok_roubado_9
dev:aparelho-clonado-7
```

### Trocar o modelo
1. Treinar (`train_and_export.py`) e conferir o relatório e a **paridade** (`parity.csv`).
2. Colocar o `model.tree` no caminho de `fraud.model.path`.
3. **Fazer o deploy** (não há recarga a quente). Um modelo inválido impede o serviço de subir: o deploy falha, e o tráfego
   continua no modelo anterior.
4. Confirmar no log de inicialização o `sha256`, o número de árvores e de nós.

### Ajustar os limiares
Use o relatório do treino (precisão × recall por limiar) e o custo de cada erro para o negócio. Mude `fraud.threshold.*` e
faça deploy. Acompanhe a taxa de REVIEW e DENY (métrica `fraud.decisions`).

### Investigar "meu pagamento foi negado"
1. Pegue a chave de idempotência (`attempt`) da requisição.
2. Busque `fraud.decision attempt=<chave>` nos logs: veja `verdict`, `score`, `reasons`, `path`.
3. Traduza o código pelo quadro acima. Se `degraded=true`, o antifraude falhou (procure `fraud.stage_failure`).
4. **Não revele** o motivo ao cliente: a API devolve só o código genérico `DECLINED`.

## Alertas sugeridos
Falhas de etapa ou fallback acima de 1% do tráfego; qualquer `unsupported_channel`; `sha256` do modelo mudando sem deploy;
p99 de latência acima de 40 ms; salto na taxa de DENY ou REVIEW; blocklist vazia por engano (`fraud.blocklist.size`).

## Antes de ir para produção

- [X] `InMemoryStatsStore` trocado por Redis (um script Lua atômico, TTL) se houver mais de uma instância.
- [ ] Modelo **treinado com dados reais** e limiares calibrados (o modelo de exemplo é só para desenvolvimento).
- [ ] Limites e janela noturna confirmados com compliance.
- [ ] Níveis de log em `INFO` (aprovações em `DEBUG` desligadas) e métricas ligadas.
- [ ] Teste de carga repetido com o Redis real e com o nível de log de produção.
- [ ] Decidir se o REVIEW será integrado (06) ou tratado como DENY enquanto isso.
- [X] Implementar o jdbc da blocklist e a recarga a quente.
- [ ] Implementar a inserção de keys na blocklist
- [X] Mudar a interface `FraudGatewayImpl` para receber um record `AttemptRequest` e devolver um `AssessmentResult`
- [X] Implementar o step de geo location na pipeline
- [X] Constraints: `UNIQUE (account_id)` em `ledger_snapshots`, `CHECK (balance >= 0)`, uma reserva por transação.
- [ ] Garantir que `fraud.mocked-gateway.enabled` nunca seja `true` em produção; o gateway real precisa da condição inversa.
- [ ] Manual review hoje devolve 500 ("not implemented"): mapear para status próprio (202) e ajustar o k6 e o `transfer_errors`.
- [ ] Observabilidade no teste de carga: tail sampling no collector, fila do `BatchSpanProcessor` maior, filtro de logs por severidade, MDC só com as chaves usadas.
- [ ] Reconciliação automatizada (`reconcile.sql` + `reconcile.sh`) ao fim de todo teste de carga.
- [X] Lock das contas por ordem de ID (evita deadlock em A->B e B->A) e teste com conta quente.
- [ ] Teste de idempotência concorrente (mesma chave em muitas VUs; 1 transação por chave).
- [ ] Teste de capacidade: patamar constante de 10 a 15 min a ~70% do joelho; cenários com 3% de manual review e tráfego concentrado em poucos destinos; fraud real no teste final.
- [ ] Investigar stalls (`dropped_iterations`, p99): `cpu.stat` do cgroup, pausas de GC, `preAllocatedVUs: 500`.
- [ ] `fillfactor` de 80 a 90 em `ledger_snapshots` e `ledger_reservations`; acompanhar autovacuum e WAL.
- [ ] Dinheiro: manter valor exato. Se o objetivo for desempenho, `long` em menor unidade (centavos) em vez de `BigDecimal`.
- [ ] Job de reconciliação em produção, com janela recente e métrica de violações.

## Capacidade medida (teste de carga)

Data: 2026-12-12 · Branch: `feature/implement-mocked-fraud-gateway-to-use-in-transfer-capacity-test`

### Resultado

| | Rodada A | Rodada B |
|---|---|---|
| Pico alvo | 400 it/s (24.000/min) | **500 it/s (30.000/min)** |
| Duração do cenário | 6 min | 8 min 30 s |
| Transferências concluídas (201) | 84.149 | **154.526** |
| Média no cenário | ~234/s (~14.000/min) | ~303/s (~18.180/min) |
| Iterações descartadas (`dropped_iterations`) | 0 | **123** (0,08%) |
| Erros / 5xx / 409 / 422 | 0 / 0 / 0 / 0 | 0 / 0 / 0 / 0 |
| Latência da transferência (média / p50) | 43 ms / 37 ms | 68 ms / 41 ms |
| p95 / p99 | 87 ms / 219 ms | 231 ms / 570 ms |
| Máximo | 620 ms | 1,8 s |
| VUs usadas (máx.) | 96 | 315 |
| Veredito do k6 | aprovado | **reprovado** (só `dropped_iterations`) |

A latência da rodada B é do teste inteiro, com todos os degraus misturados. O degrau de 500 sozinho é pior que esses números.
Pico observado no Grafana no degrau de 500 (req/s): _preencher_.

Total de requisições HTTP na rodada B: 166.526 (154.526 transferências + 12.000 de setup: 4.000 contas, 4.000 chaves Pix e 4.000 depósitos).

### Banco e pool durante o teste

- Deadlocks: 0. Conflitos: 0.
- Rollbacks: 4.016 contra 647.129 commits (0,6%), contadores acumulados do banco.
- Hikari: no máximo 4 conexões ativas de 20, pending 0, timeouts 0, acquire máximo ~2,3 ms.
- Consistência (reconciliação após o teste): zero violações. Todas as transferências têm 2 entries que somam zero, o saldo de cada snapshot bate com a soma das entries, e o total (400.000.000) bate com o depositado (4.000 × 100.000).

### Ambiente

- App: 2 CPUs, 2 GB, JVM `-Xms1g -Xmx1g`, G1. Tomcat com 64 threads, `accept-count` 200.
- Postgres 17-alpine: 2 CPUs, 2 GB. Hikari: máximo 20, mínimo 10, `connection-timeout` 2 s.
- Fraud **mockado**: latência base 30 ms (com jitter), 0% de manual review.
- Dataset: 4.000 contas, depósito de 100.000 em cada, transferência de 10,00, origem em rodízio e destino aleatório (sem conta quente).
- k6, app, Postgres, Redis e a stack de observabilidade na **mesma máquina** (12 CPUs), com o agent do OTel ligado.

### Leitura para operação

- **Comprovado sem ressalvas:** 400 it/s (24.000/min), com p95 de 87 ms e zero descartes.
- **Atingido com ressalvas:** 500 it/s (30.000/min), sem erros, mas com stalls (p99 de 570 ms, máximo de 1,8 s, 123 descartes). O joelho está entre 400 e 500.
- **Limite operacional sugerido: 300 it/s (18.000/min)**, cerca de 60% do pico atingido e 75% do pico limpo. Alerta em 70% disso (~210 it/s) e revisão de capacidade se a média passar de 250 it/s.
- Estes números valem para este cenário. Não cobrem manual review, fraud real, conta quente, estado estável longo (10 a 15 min), nem falhas no meio da carga.