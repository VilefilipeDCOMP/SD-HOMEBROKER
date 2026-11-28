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

### 4. Acessar o sistema

Acesse http://localhost:8081 no navegador.

### 5. Encerrar a aplicação

```bash
docker compose down
```

## Relatórios técnicos

- Parte 1: [PDF](latex/SD___Homebroker_Parte_1.pdf) | [LaTeX](latex/SD___Homebroker_Parte_1.tex)
- Parte 2: [PDF](latex/SD___Homebroker_Parte_2.pdf) | [LaTeX](latex/SD___Homebroker_Parte_2.tex)
