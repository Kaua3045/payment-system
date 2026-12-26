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
- [X] Garantir que `fraud.mocked-gateway.enabled` nunca seja `true` em produção; o gateway real precisa da condição inversa.
- [ ] Manual review hoje devolve 500 ("not implemented"): mapear para status próprio (202) e ajustar o k6 e o `transfer_errors`.
- [ ] Observabilidade no teste de carga: tail sampling no collector, fila do `BatchSpanProcessor` maior, filtro de logs por severidade, MDC só com as chaves usadas.
- [ ] Reconciliação automatizada (`reconcile.sql` + `reconcile.sh`) ao fim de todo teste de carga.
- [X] Lock das contas por ordem de ID (evita deadlock em A->B e B->A) e teste com conta quente.
- [X] Teste de idempotência concorrente (mesma chave em muitas VUs; 1 transação por chave).
- [ ] Teste de capacidade: patamar constante de 10 a 15 min a ~70% do joelho; cenários com 3% de manual review e tráfego concentrado em poucos destinos; fraud real no teste final.
- [X] Investigar stalls (`dropped_iterations`, p99): `cpu.stat` do cgroup, pausas de GC, `preAllocatedVUs: 500`.
- [ ] `fillfactor` de 80 a 90 em `ledger_snapshots` e `ledger_reservations`; acompanhar autovacuum e WAL.
- [ ] Dinheiro: manter valor exato. Se o objetivo for desempenho, `long` em menor unidade (centavos) em vez de `BigDecimal`.
- [ ] Job de reconciliação em produção, com janela recente e métrica de violações.
- [ ] Mask de dados sensíveis nos logs (conta, chave Pix, cartão, aparelho).

## Capacidade medida (teste de carga)

Período: 2026-12-12 a 2026-12-14 · Branch: `feature/implement-mocked-fraud-gateway-to-use-in-transfer-capacity-test`
Meta: ~340 req/s em 1 instância (fraud real por regra, no máximo 50 ms).

### Resumo

- **Melhor resultado com o fraud mockado:** 600 it/s (36.000/min) por 3 min, com 0 erros, p95 de 49 ms e p99 de 89 ms, em 1 instância de 2 CPUs (Postgres em `tmpfs`, sem Elasticsearch). Também passou limpo 300 it/s por 10 min depois de 3 min de aquecimento (p95 48 ms, p99 51 ms).
- **O próximo limite da app é a CPU**, e não o pool, o GC ou as virtual threads: ~50% a 300 it/s, ~65% a 400, ~75% a 500 e ~88% a 600. Isso dá ~3 ms de CPU por transferência e um teto por CPU em ~650 a 700 it/s (estimativa, não medida).
- **O que limitou os testes locais foi o fsync do WAL do Postgres no disco do PC**, e não a aplicação (seção abaixo). Com o Postgres em disco, o melhor resultado limpo foi 400 it/s numa rampa com degraus de 1 min, e 300 it/s constantes não se sustentaram.
- **Ainda não medido:** fraud real, armazenamento e topologia de produção (RDS + Fargate), manual review, conta quente em ritmo alto, execução longa.
- **Planejamento provisório:** 340 it/s só é seguro se o fraud real custar pouca CPU, o commit no RDS tiver cauda baixa (regra prática: p99.9 ≲ 30 ms) e a tarefa Fargate tiver CPU suficiente (ver "Produção").

### Melhor resultado (fraud mockado, Postgres em tmpfs)

Teste em degraus: 2 min até 300 it/s; 1 min até 400 e 3 min de patamar; o mesmo para 500 e 600.

- 370.135 transferências concluídas em 14 min; 0 erros (5xx/409/422); 64 descartes (0,017%).
- p95 de 48,9 ms, p99 de 89 ms, máximo de 2,09 s (um evento isolado, perto de um checkpoint forçado).
- Hikari: no máximo 4 conexões ativas de 20, pending 0, timeouts 0, tempo de uso da conexão de ~0,35 a 0,7 ms.
- GC com pausas de ~4 ms e ~0,5 young GC por segundo.
- Banco: ~2,4 mil commits/s a 600 it/s, ~550 MiB, WAL de 960 MiB (~2,6 KB por transferência), cache hit de 89% (`shared_buffers` padrão de 128 MB), dead tuples até 60 mil com o autovacuum acompanhando.
- O p50 de ~34 ms é praticamente o fraud mockado (média de 30 ms).

Patamar constante: 300 it/s por 10 min (depois de 3 min de aquecimento), 207.599 transferências, 0 erros, 0 descartes, p95 de 48 ms, p99 de 51 ms, máximo de 146 ms; CPU da app em ~50%.

### O que limitou localmente: fsync do WAL

- Cada transferência faz um commit, e o commit só termina depois que o WAL é gravado e sincronizado em disco (fsync). Só uma sessão faz o flush por vez, e as outras esperam nele.
- Durante as paradas, 18 a 19 das 20 conexões estavam em `LWLock:WALWrite` e 1 em `IO:WalSync`, com a app a ~42% de CPU, o Postgres a ~13% e o k6 a 5 a 12%. Ninguém estava ocupado: tudo esperava o disco. Pela lei de Little, 19 esperando a ~300 commits/s dá ~60 ms ou mais por commit (o normal é 1 a 2 ms).
- Efeito em cadeia: conexões do Hikari presas, pending de 22 a 600 (sem teto de concorrência nas virtual threads), timeouts de 2 s, 500 e descartes no k6.
- Prova por exclusão: com o Postgres em `tmpfs` (sem fsync de disco) e o Elasticsearch fora, o mesmo teste passou limpo. O tempo de uso da conexão caiu de 2 a 9 ms para ~0,35 ms, e o pending ficou em 0.
- Ressalvas: duas variáveis mudaram juntas (`tmpfs` e Elasticsearch fora), o PC chegou a ~25 de 30 GB de RAM com navegador aberto, e o ES ainda escrevia ~2 GB no mesmo disco. A conclusão firme é "commit esperando o flush do WAL"; a causa exata da lentidão do flush (modelo do disco `NVME M.2 LEXAR 500GB`, vizinhos no mesmo disco, pressão de memória) não foi isolada.
- Regra de tolerância: uma parada de flush de duração D esgota o pool quando D > pool ÷ taxa. Com 20 conexões e 340 it/s são ~60 ms.

### Hipóteses testadas e descartadas

- **Virtual threads:** não são a causa. Sem teto de concorrência elas amplificam a parada (pending de 400 a 600). Desligar só deslocou a fila para o Tomcat (p95 de 2,65 s).
- **Throttling de CPU da cota (`cpus: 2`):** real na partida a frio e no setup (+200 períodos, ~58 s), mas pequeno na fase de carga da rodada com aquecimento (+24 períodos, ~2,9 s). Não foi a causa principal.
- **Partida a frio da JVM:** contribuiu nas rodadas sem aquecimento; o aquecimento de 3 min adiou o colapso, mas não o evitou.
- **Pinning de virtual threads:** nenhuma ocorrência com `-Djdk.tracePinnedThreads`.
- **k6 como gargalo:** não (5 a 12% de CPU).
- **Pool do Hikari:** nunca saturou pela carga, só pelas paradas.

### Contenção (Postgres em disco, 200 it/s por 3 min, valor 1,00)

Cruzadas (5 pares), destino quente (5 contas; `hot_destination` o cenário executado) e origem quente (5 contas): 0 erros e 0 deadlocks. Origem quente com 1 conta a 100 it/s: p95 de 58 ms. O teto por conta quente não foi encontrado; repetir em ritmo maior com o Postgres em `tmpfs`.

### Ambiente de teste

- PC: Ryzen 5 5600G (6 núcleos, 12 threads), 30 GB de RAM. App, Postgres, Redis, k6 e a observabilidade na mesma máquina.
- App: 1 instância, 2 CPUs (cota `cpus: 2`), 2 GB, `-Xms1g -Xmx1g`, G1. Virtual threads: ativado em todos os cenários, quando não foi ativado em outros testes, só mudou de o hikari parou de dar timeout e o tomcat começou a dar timeout. Hikari com máximo de 20 e `connection-timeout` de 2 s.
- Postgres 17-alpine, 2 CPUs, 3 GB de `tmpfs` nas rodadas de melhor resultado.
- Fraud mockado: base de 30 ms (sleep de 15 a 45 ms), 0% de manual review.
- Dataset: 4.000 contas com depósito de 100.000, transferência de 10,00, origem em rodízio e destino aleatório.
- Elasticsearch e Kibana fora nas melhores rodadas; traces só para o Tempo; o agent do OTel segue exportando.

### Limitações (o que estes números não cobrem)

- Fraud real (o mock dorme, mas não gasta CPU); manual review; origem uniforme.
- Sem fsync (`tmpfs`) e sem latência de rede entre app e banco.
- Banco pequeno (cabe em memória) e patamares de 3 min; sem soak.
- A CPU do Ryzen é mais rápida que uma vCPU de nuvem.
- Reconciliação das rodadas de `tmpfs` ainda pendente (esperado no teste em degraus: 374.135 transações COMPLETED e soma de saldos de 400.000.000).

### Produção (AWS: RDS + Fargate): o que pode impactar e como cuidar

| Risco | Por quê | Como cuidar e medir |
|---|---|---|
| Latência de commit no RDS | Todo commit espera o flush do WAL. Multi-AZ com uma réplica replica de forma síncrona e soma latência. | Medir a cauda do commit a partir da mesma VPC (pgbench com INSERT + COMMIT). Acompanhar `WriteLatency`, `DiskQueueDepth` e os eventos `IO:WALSync` e `LWLock:WALWrite` no Performance Insights. Avaliar Multi-AZ DB cluster (WAL em NVMe local) ou volume de log dedicado (exige Provisioned IOPS). Nunca `synchronous_commit=off` no ledger. |
| Limites de I/O do volume e da instância | gp3 tem IOPS e vazão base limitadas em volumes pequenos, e classes "up to" só sustentam o pico por tempo limitado. | Alarmes em `EBSIOBalance%` e `EBSByteBalance%`. Dimensionar classe e volume pela carga de WAL e checkpoint, e não só pelos GB. |
| Checkpoints | Competem com o WAL pelo disco. | `log_checkpoints` e `pg_stat_checkpointer`; ajustar `max_wal_size` e `checkpoint_timeout` no parameter group, até quase todos serem por tempo. |
| CPU da tarefa Fargate | Uma vCPU da Fargate rende menos que o Ryzen, e o custo do fraud real é desconhecido. Sidecars (OTel) dividem a CPU da tarefa. | Medir CPU por transferência na própria Fargate; alvo de ≤ 65 a 70% a 340 it/s; começar com 4 vCPU e contar os sidecars. |
| Partida a frio no deploy | A JVM fria colapsou localmente a 300 it/s. | Slow start no target group do ALB (30 a 900 s) e health check de prontidão; subir a tarefa nova antes de parar a antiga. O slow start não vale para o primeiro alvo de um grupo vazio nem com os algoritmos least outstanding requests ou weighted random. |
| Uma instância só | Deploy, crash ou queda de AZ geram indisponibilidade. | Pelo menos 2 tarefas em AZs diferentes, cada uma dimensionada para a carga inteira. A idempotência e o stats store já são compartilhados (Postgres e Redis). |
| Latência de rede app→RDS | ~16 statements por transferência, e cada round trip soma. | Medir o RTT; reduzir statements (`UPDATE ... RETURNING`, lock das contas em um `SELECT`, JOIN de pix key e conta). |
| Pool e sobrecarga | Uma parada de flush de ~60 ms esgota 20 conexões. | Filtro de admissão com 503 e `Retry-After`; `connection-timeout` curto; pool de 30 a 40; somar tarefas × pool contra o limite de conexões do RDS. |
| Memória da tarefa | A Fargate mata por OOM. | `-Xmx` em ≤ 60 a 70% da memória da tarefa (aqui: heap de 1 GB, uso de ~1,3 GB). |
| Idempotência | A chave é gravada no Redis antes do efeito e trava até o TTL se a app cair. O `UNIQUE` em UUID v4 cresce ~1 GB por dia a 340/s (estimativa) e infla o WAL com imagens de página. | Postgres como fonte de verdade (`INSERT ... ON CONFLICT` dentro da transação), Redis só como cache de replay, retenção de 24 h com partição por dia e microbenchmark de v4 contra v7. |

### Validação antes de firmar o TPS (staging com a topologia de produção)

- [ ] pgbench de commit no RDS, a partir da mesma VPC (20 clientes, 2 min), p99 e p99.9.
- [ ] Teste em degraus 340, 450 e 550 it/s via ALB → Fargate → RDS, com o k6 rodando dentro da VPC, fraud real e contas suficientes para a regra de velocidade; patamares de 3 min e reconciliação no fim.
- [ ] CPU por transferência medida na Fargate, para ajustar as vCPU.
- [ ] Alarmes: `WriteLatency`, `EBSIOBalance%`, `DiskQueueDepth`, pending do Hikari, 503 e p99.
- [ ] Reconciliação das rodadas em `tmpfs` e soak de 30 min a ~70% do teto, quando houver janela.

### Leitura para operação

- Comprovado local (mock, sem fsync): 600 it/s por 3 min e 300 it/s por 10 min. Total de 421 req/s (fraud mockado + Postgres em tmpfs) com p95 de 48 ms e p99 de 89 ms.
- Comprovado local (Postgres em disco do PC): 400 it/s numa rampa de 1 min por degrau; 300 constantes não sustentaram (fsync do disco local).
- Meta de 340 req/s: ~1,8× abaixo do teto da app no cenário mockado, mas a decisão depende de (1) CPU do fraud real, (2) latência de commit do RDS e (3) vCPU da Fargate. Nenhum dos três foi medido ainda.