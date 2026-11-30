# SD-HOMEBROKER

Simulador multiplayer de bolsa de valores desenvolvido para a disciplina de Sistemas Distribuídos da Universidade Federal de Sergipe (UFS).

## Como executar

### Pré-requisitos

- Docker
- Docker Compose

### 1. Clonar o repositório

```bash
git clone https://github.com/VilefilipeDCOMP/SD-HOMEBROKER.git
cd SD-HOMEBROKER
```

### 2. Configurar o ambiente

```bash
cp .env.example .env
```

Edite o arquivo `.env` e configure as credenciais do PostgreSQL.

### 3. Iniciar a aplicação

```bash
docker compose up --build -d
```

#### Ativar os NPCs e os eventos econômicos

Para iniciar com investidores automatizados, use o perfil `simulation` ao subir os serviços. Se a aplicação já estiver em execução, o mesmo comando aplica o perfil ao backend.

```bash
SPRING_PROFILES_ACTIVE=simulation docker compose up --build -d
```

Use `docker compose logs -f backend` para acompanhar os envios de ordens dos NPCs (`NPC_ORDER_SUBMITTED`). Os eventos econômicos aparecem no feed do Home Broker. Por padrão, o primeiro evento ocorre após 10 minutos.

#### Demonstrar notícias e negociações

O perfil `demo` também ativa `simulation` e publica a primeira notícia após 30 segundos, com o mesmo intervalo entre as seguintes.

```bash
SPRING_PROFILES_ACTIVE=demo docker compose up --build -d
```

O perfil `demo` prepara a conta `vendedor_demo` com 100 ações por ativo quando a posição ainda não existe. Para iniciar uma negociação, entre nessa conta e envie uma venda com preço-limite igual ou inferior a uma oferta de compra no livro. Quando um NPC compra ações e fica sem ordem aberta no ativo, ele pode ofertar essas ações em um ciclo posterior.

Para demonstrar negociações automáticas, use `demo-auto`:

```bash
SPRING_PROFILES_ACTIVE=demo-auto docker compose up --build -d
```

O perfil usa as contas `npc_demo_ativo` e `npc_demo_conservador`. Na criação, cada conta recebe saldo e 100 ações por ativo. Um NPC compra e o outro vende pelo mesmo preço-limite. A cada notícia, publicada em intervalos de 30 segundos, eles invertem os papéis para o ativo afetado e substituem as ofertas próprias que ficaram fora do novo limite. As ordens passam pelo mesmo motor de negociação usado pelas contas humanas.

### 4. Acessar o sistema

Acesse http://localhost:8081 no navegador.

### 5. Encerrar a aplicação

```bash
docker compose down
```

## Relatórios técnicos

- Parte 1: [PDF](latex/SD___Homebroker_Parte_1.pdf) | [LaTeX](latex/SD___Homebroker_Parte_1.tex)
- Parte 2: [PDF](latex/SD___Homebroker_Parte_2.pdf) | [LaTeX](latex/SD___Homebroker_Parte_2.tex)
