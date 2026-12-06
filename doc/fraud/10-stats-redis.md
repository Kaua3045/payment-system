# 10 — Stats com Redis

Como o antifraude lembra o que cada conta de origem fez recentemente, e como isso funciona dentro do Redis.
Decisão: `doc/decisions/0013-stats-de-velocity-em-redis.md`.

## O que é o `Stats`

Fotografia do histórico recente de uma **conta de origem**, entregue às regras e ao score:

| Campo | Significado |
|---|---|
| `count1m` / `count1h` / `count24h` | tentativas nas últimas 1 min / 1 h / 24 h (aprovadas ou não) |
| `sum1h` / `sum24h` | soma dos valores dessas tentativas |
| `distinctPayees24h` | beneficiários distintos nas últimas 24 h |
| `avgAmount` | média dos valores **aprovados** (histórico do perfil) |
| `knowPayee` | o beneficiário desta tentativa já foi aprovado antes? |
| `lastSeen` | última localização **confiável** (de uma tentativa aprovada) e quando |

O `load` nunca conta a própria tentativa que está sendo avaliada (mesmo id).

## Quem usa o quê

| Implementação | Onde | Observação |
|---|---|---|
| `InMemoryStatsRepository` | testes unitários, execução local sem Redis | estado na JVM, some no restart, não é compartilhado |
| `RedisStatsRepository` | **produção** e testes de integração | estado no Redis, compartilhado entre instâncias |

Seleção do bean: _preencher com a propriedade/profile usado._

## O que existe no Redis

Para uma origem `X` (o `{X}` com chaves faz parte do nome):

| Chave | Tipo | Conteúdo | TTL |
|---|---|---|---|
| `fraud:stats:{X}:events` | ZSET | membro = id da tentativa, score = horário em millis | 25 h |
| `fraud:stats:{X}:data` | HASH | id da tentativa → `valor\|beneficiário` | 25 h |
| `fraud:stats:{X}:payees` | SET | beneficiários já aprovados | 7 dias |
| `fraud:stats:{X}:profile` | HASH | `count`, `sumCents`, `loc`, `locAt` | 7 dias |

Por que separar `events` e `data`: o ZSET é bom para "tudo entre tal e tal horário" (as janelas), mas o
membro é só o id; o valor e o beneficiário ficam no HASH, ligados pelo id.

### Exemplo

Duas tentativas de R$ 5,00 para o mesmo beneficiário `P`, a primeira aprovada em São Paulo, a segunda em revisão:

```
events   : tx-1 -> 1796503301070 ; tx-2 -> 1796503361070
data     : tx-1 -> "5.00|P" ; tx-2 -> "5.00|P"
payees   : { P }                          (só tx-1 aprendeu)
profile  : count=1 sumCents=500 loc={"lat":..,"lon":..,"countryCode":"BR"} locAt=1796503301070
```

Para a próxima tentativa o `load` devolve `count24h=2`, `sum24h=10.00`, `avgAmount=5.00`,
`knowPayee=true`: a tentativa em revisão conta na velocity, mas não entrou no perfil.

## `load` passo a passo

Um único script Lua (`LOAD`):

1. Calcula o limite `agora - 24h` e **apaga** do ZSET e do HASH os eventos mais antigos (em lotes de 500).
2. Lê os eventos da janela, os dados deles, os campos do perfil e se o beneficiário está no SET `payees`.
3. Em Java: ignora o próprio id, soma/conta por janela (1 min, 1 h, 24 h), monta a média
   (`sumCents / count`, 2 casas, `HALF_EVEN`) e o `lastSeen`.

Se o JSON da localização estiver corrompido, `lastSeen` fica `null` e o resto segue normal (log de aviso).

## `record` passo a passo

Um único script Lua (`RECORD`):

1. Se o id da tentativa já existe em `events`, **sai sem fazer nada** (idempotente).
2. Apara eventos fora da janela.
3. Grava o evento em `events` e `data` e renova o TTL de 25 h.
4. **Só se o veredito for `APPROVE`:** adiciona o beneficiário a `payees`, incrementa `count`, soma
   `sumCents`, grava `loc`/`locAt` (se houver localização) e renova o TTL de 7 dias.

Regra de ouro: **toda tentativa conta para velocity; só aprovada aprende.** Se negadas ensinassem o perfil,
um fraudador "treinaria" a conta da vítima; e uma tentativa suspeita de outra cidade não pode mover a
"última localização confiável" (senão a segunda tentativa passaria pela checagem de viagem impossível).

## Decisões técnicas e o porquê

- **Lua:** o Redis roda o script inteiro sem intercalar outras requisições. Dá a atomicidade que o
  `synchronized` dava, mas valendo entre instâncias.
- **`{origin}` no nome da chave:** em Redis Cluster, só chaves do mesmo slot podem ser usadas juntas num
  script; o texto entre chaves define o slot.
- **Soma em centavos inteiros:** `HINCRBY` é exato; ponto flutuante perderia precisão com dinheiro.
- **Dois TTLs:** eventos só importam dentro da janela (25 h, 1 h de folga); o perfil (quem a pessoa costuma
  pagar, quanto) vale por mais tempo (7 dias, renovado a cada aprovação).
- **Template `RedisTemplate<String, String>` dedicado:** os `ARGV` do script precisam ir como texto puro;
  o template padrão (serializador JDK) enviaria bytes binários.

## Como inspecionar no `redis-cli`

```bash
SCAN 0 MATCH "fraud:stats:*" COUNT 100
ZRANGE  "fraud:stats:{ORIGEM}:events"  0 -1 WITHSCORES
HGETALL "fraud:stats:{ORIGEM}:data"
SMEMBERS "fraud:stats:{ORIGEM}:payees"
HGETALL "fraud:stats:{ORIGEM}:profile"
PTTL    "fraud:stats:{ORIGEM}:events"
```

Para limpar uma origem: `DEL` nas quatro chaves.

## Limitações conhecidas

- O `record` roda antes do ledger: uma transferência aprovada pelo antifraude e rejeitada depois
  (ex.: `insufficient_funds`) já entrou no perfil e na média.
- Redis fora do ar: a exceção propaga; `null` do script vira `Stats` vazio (fail-open). Política a definir.
- Horário dos eventos com precisão de milissegundos; bordas de janela podem variar menos de 1 ms em
  relação ao in-memory.
- Janela (24 h) e TTLs são constantes em `RedisStatsRepository`; ainda não vêm de configuração.
- O perfil expira após 7 dias sem aprovação: a conta volta a ser tratada como nova.

## Código e testes

- `infrastructure/frauds/stats/RedisStatsRepository` e `InMemoryStatsRepository`
- Contrato: `application/repositories/StatsRepository`
- Testes: `RedisStatsRepositoryTest` (Redis real: idempotência, janelas e bordas, aprendizado,
  `lastSeen`, TTL, isolamento por origem, concorrência)

## Os scripts Lua

`load` e `record` são cada um **um script Lua**. O Redis executa o script inteiro de uma vez, sem deixar outra
requisição entrar no meio; é isso que garante a atomicidade.

### Como ler Lua (o mínimo)

| Lua | Significado |
|---|---|
| `KEYS[1]`, `KEYS[2]`... | as chaves passadas pelo Java. **Índices começam em 1** |
| `ARGV[1]`, `ARGV[2]`... | os argumentos passados pelo Java, **sempre texto** |
| `redis.call('CMD', ...)` | executa um comando Redis e devolve o resultado |
| `local x = ...` | variável local |
| `a .. b` | concatena texto (o `+` do Java com String) |
| `#lista` | tamanho da lista |
| `unpack(lista)` | espalha a lista em argumentos (`ZREM key a b c`) |
| `tonumber(x)` | texto para número |
| `~=` | diferente (o `!=` do Java) |
| `--` | comentário |

### O que o Java passa para o script

`keys(origin)` entrega as chaves sempre nesta ordem:

| Posição | Chave | Tipo |
|---|---|---|
| `KEYS[1]` | `...:events` | ZSET |
| `KEYS[2]` | `...:data` | HASH |
| `KEYS[3]` | `...:payees` | SET |
| `KEYS[4]` | `...:profile` | HASH |

### `TRIM`: apagar o que passou de 24 h

Pedaço compartilhado por `LOAD` e `RECORD`. Os dois definem a variável `cutoff` (agora − 24 h, em millis) antes dele.

```lua
while true do
  -- ids dos eventos com horário MENOR que o cutoff, no máximo 500 por vez
  -- o "(" torna o limite exclusivo: um evento exatamente no limite fica (igual ao isBefore do in-memory)
  local old = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', '(' .. cutoff, 'LIMIT', 0, 500)
  if #old == 0 then break end              -- nada mais para apagar
  redis.call('ZREM', KEYS[1], unpack(old)) -- tira os ids do ZSET
  redis.call('HDEL', KEYS[2], unpack(old)) -- e os mesmos ids do HASH de dados
end
```

O lote de 500 existe porque `unpack` tem limite de argumentos: milhares de eventos expirados de uma vez estourariam.
Os dois apagamentos andam juntos para não sobrar dado órfão.

Exemplo: `cutoff = 2000`, ZSET com `tx-1 → 1000` e `tx-2 → 5000`. Rodada 1: `old = [tx-1]`, remove. Rodada 2: `old = []`, `break`. Sobra `tx-2`.

### `LOAD`: ler tudo numa viagem

Argumentos: `ARGV[1]` = cutoff em millis; `ARGV[2]` = beneficiário da tentativa atual.

```lua
local cutoff = tonumber(ARGV[1])
-- TRIM
return {
  redis.call('ZRANGEBYSCORE', KEYS[1], cutoff, '+inf', 'WITHSCORES'),         -- [id, horário, id, horário, ...]
  redis.call('HGETALL', KEYS[2]),                                             -- [id, "valor|benef", ...]
  redis.call('HMGET', KEYS[4], 'count', 'sumCents', 'loc', 'locAt'),          -- campo ausente vem nulo
  redis.call('SISMEMBER', KEYS[3], ARGV[2])                                   -- 1 = beneficiário conhecido, 0 = não
}
```

O script devolve **sempre 4 itens**, mesmo sem histórico (`[[], [], [nulo, nulo, nulo, nulo], 0]`). O Java confere
`result.size() < 4` para detectar resposta inesperada.

| Posição no Java | Conteúdo |
|---|---|
| `result.get(0)` | eventos da janela com o horário |
| `result.get(1)` | dados (valor e beneficiário) de cada evento |
| `result.get(2)` | `[count, sumCents, loc, locAt]` do perfil |
| `result.get(3)` | `1` ou `0`: beneficiário conhecido? |

O script só **busca** (e apara). Quem faz as contas é o Java: junta cada id ao seu dado, ignora o próprio id da
tentativa, soma e conta por janela (1 min, 1 h, 24 h), calcula a média (`sumCents / count`, 2 casas, `HALF_EVEN`) e monta o
`lastSeen`. Se o JSON da localização estiver corrompido, `lastSeen` fica `null` e o resto segue.

### `RECORD`: gravar sem corrida

| ARGV | Valor |
|---|---|
| 1 | cutoff (agora − 24 h, millis) |
| 2 | id da tentativa |
| 3 | horário da tentativa (millis) |
| 4 | valor como texto (`"5.00"`) |
| 5 | beneficiário |
| 6 | `"1"` se APPROVE, `"0"` se não |
| 7 | valor em centavos (`"500"`) |
| 8 | JSON da localização, ou `""` |
| 9 | TTL dos eventos (ms) |
| 10 | TTL do perfil (ms) |

```lua
local cutoff = tonumber(ARGV[1])
if redis.call('ZSCORE', KEYS[1], ARGV[2]) then return 0 end  -- id já gravado: sai sem fazer nada (idempotência)
-- TRIM
redis.call('ZADD', KEYS[1], ARGV[3], ARGV[2])                -- evento: id com o horário como score
redis.call('HSET', KEYS[2], ARGV[2], ARGV[4] .. '|' .. ARGV[5])  -- dado: id -> "valor|beneficiário"
redis.call('PEXPIRE', KEYS[1], ARGV[9])                      -- renova a vida de events e data (25 h)
redis.call('PEXPIRE', KEYS[2], ARGV[9])
if ARGV[6] == '1' then                                       -- só APPROVE aprende
  redis.call('SADD', KEYS[3], ARGV[5])                       -- beneficiário passa a ser conhecido
  redis.call('HINCRBY', KEYS[4], 'count', 1)                 -- mais uma aprovada
  redis.call('HINCRBY', KEYS[4], 'sumCents', ARGV[7])        -- soma em centavos inteiros (exato)
  if ARGV[8] ~= '' then                                      -- só se veio localização
    redis.call('HSET', KEYS[4], 'loc', ARGV[8], 'locAt', ARGV[3])
  end
  redis.call('PEXPIRE', KEYS[3], ARGV[10])                   -- renova a vida de payees e profile (7 dias)
  redis.call('PEXPIRE', KEYS[4], ARGV[10])
end
return 1
```

Por que um script só: sem ele, duas requisições simultâneas com o mesmo id poderiam passar juntas pelo "já existe?"
e gravar duas vezes. Dentro do script não existe "juntas".

Exemplo: `tx-9`, R$ 5,00, aprovada, São Paulo, beneficiário `P`:

```
ZSCORE events tx-9                 -> ausente, segue
TRIM                               -> remove eventos > 24 h
ZADD events 1796503301070 tx-9
HSET data tx-9 "5.00|P"
PEXPIRE events/data 25 h
(aprovada)
SADD payees P
HINCRBY profile count 1            -> 1
HINCRBY profile sumCents 500       -> 500
HSET profile loc {...} locAt 1796503301070
PEXPIRE payees/profile 7 dias
```

Se o veredito fosse `MANUAL_REVIEW`, rodariam só os passos até o `PEXPIRE` de `events`/`data`: a tentativa conta na
velocity, mas não ensina o perfil.

### Testando um script à mão

```bash
# o número depois do script diz quantos argumentos seguintes são CHAVES; o resto vira ARGV
EVAL "return redis.call('ZCARD', KEYS[1])" 1 "fraud:stats:{ORIGEM}:events"
```