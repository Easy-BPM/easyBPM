# EasyBPM Extensions — arquitetura e experiência proposta

Objetivo: permitir que desenvolvedores ampliem o EasyBPM e que outros sistemas consumam sua API. Fonte: [Epic #93](https://github.com/Easy-BPM/easyBPM/issues/93). Estes desenhos representam a direção do produto; não significam que o catálogo visual ou o runtime de extensões já estejam disponíveis.

## Vocabulário

- **Extensão:** pacote versionado que descreve uma ou mais ações.
- **Ação:** operação escolhida por quem modela um processo.
- **Extension SDK:** contratos e ferramentas para criar e validar extensões.
- **Client SDK:** biblioteca para chamar a API existente do EasyBPM.

## Entregas e fronteiras

```mermaid
flowchart LR
    A["Primeira entrega<br/>Descritor + validação + catálogo autenticado"] --> B["Modeler<br/>Escolher e configurar ações"]
    B --> C["Integração HTTP<br/>Materializar configuração de api-task"]
    A --> D["Evolução posterior<br/>SPI para execução customizada no worker"]
    E["Client SDK<br/>Consumir API e permissões existentes"]
```

O primeiro incremento estabiliza o contrato do descritor e sua descoberta. A experiência visual e a execução são histórias separadas. O Client SDK pode evoluir em paralelo depois de definir seu recorte de endpoints e erros.

- [#94 — Fundação](https://github.com/Easy-BPM/easyBPM/issues/94): SDK JVM somente de contratos/validação, catálogo autenticado e descritor `net.easybpm.http@1.0.0/request`.
- [#95 — Modeler](https://github.com/Easy-BPM/easyBPM/issues/95): descoberta, configuração e persistência das ações no processo.
- [#96 — Worker](https://github.com/Easy-BPM/easyBPM/issues/96): contrato e execução das ações, com segurança e recuperação.
- [#97 — Client SDK](https://github.com/Easy-BPM/easyBPM/issues/97): consumo da API pelos sistemas externos.

O descritor inicial não contém modelo executável de HTTP, valores, defaults, scripts ou credenciais. O desenho de materialização abaixo depende de contrato posterior aprovado na história do Modeler. CRM e ERP são exemplos de pacotes futuros, não extensões entregues.

## Como as duas SDKs se encaixam

```mermaid
flowchart TB
    subgraph Desenvolvimento["Desenvolvimento de extensões"]
        Dev["Desenvolvedor"] --> SDK["Extension SDK"]
        SDK --> Package["Pacote versionado<br/>Descritor + ações"]
    end
    Package --> Approval["Operador aprova<br/>e inclui na implantação"]
    Approval --> Catalog["Catálogo autenticado<br/>de extensões disponíveis"]
    Catalog --> Modeler["Modeler<br/>Catálogo de Ações"]
    Modeler --> XML["BPMN XML<br/>configuração + origem/versionamento"]
    XML --> Backend["Backend EasyBPM<br/>valida e controla estado"]
    Backend --> DB[("PostgreSQL")]
    Backend --> Rabbit["RabbitMQ"]
    Rabbit --> Worker["Worker<br/>executa trabalho externo"]
    Worker --> External["Sistema externo"]
    External --> Worker
    Worker --> Rabbit
    Rabbit --> Backend
    System["Aplicação do cliente"] --> Client["Client SDK"]
    Client --> API["API existente<br/>Bearer + escopos/permissões"]
    API --> Backend
```

O Client SDK usa os mecanismos de autenticação e autorização existentes. Ele não acessa banco ou RabbitMQ diretamente. O worker executa a integração; o backend continua responsável por aplicar resultados e avançar o processo.

## Jornada no Modeler

```mermaid
flowchart LR
    A["Adicionar tarefa<br/>Ação"] --> B["Escolher extensão<br/>e versão exata"]
    B --> C["Selecionar ação<br/>Consultar cliente"]
    C --> D["Configurar campos<br/>e referências de credenciais"]
    D --> E["Mapear entradas<br/>clienteId → identificador"]
    E --> F["Mapear saídas<br/>nome → cliente.nome"]
    F --> G["Validar e publicar<br/>BPMN XML"]
```

O catálogo oferece operações descritas pelo pacote. O formulário de propriedades deriva de campos tipados, sem exigir que o autor escreva uma chamada HTTP. Uma extensão pode oferecer diversas ações. Credenciais aparecem por referência; o segredo não deve ser incorporado ao BPMN, descritor, catálogo ou exemplo.

## Exemplo: ação HTTP reutilizável

```mermaid
sequenceDiagram
    participant Autor as Autor do processo
    participant Modeler
    participant Catalogo as Catálogo autenticado
    participant Backend
    participant Worker
    participant CRM
    Autor->>Modeler: Escolher Consultar cliente
    Modeler->>Catalogo: Ler extensão e versão exata
    Catalogo-->>Modeler: Campos e modelo HTTP declarativo
    Autor->>Modeler: Mapear clienteId e saídas
    Modeler->>Modeler: Gerar snapshot da configuração api-task
    Modeler->>Backend: Publicar BPMN XML + origem da ação
    Backend->>Backend: Validar contrato e permissões
    Backend->>Worker: Solicitar integração pelo transporte existente
    Worker->>CRM: Executar chamada configurada
    CRM-->>Worker: Resposta
    Worker-->>Backend: Resultado pelo transporte existente
    Backend->>Backend: Persistir saídas e avançar processo
```

Nesta modalidade, o Modeler materializa o modelo HTTP em uma tarefa `api-task` existente e registra a origem: `extensionId`, versão exata e `actionId`. O BPMN persiste a configuração necessária à execução. Uma versão nova do pacote não deve alterar silenciosamente um processo já publicado. Os nomes finais dos campos seguem a especificação de implementação.

## Evolução: ação executável customizada

```mermaid
flowchart LR
    SDK["Extension SDK<br/>SPI de execução"] --> Build["Compilar e testar pacote"]
    Build --> Deploy["Operador aprova<br/>e instala no worker"]
    Ref["Tarefa com referência<br/>de ação e versão"] --> Backend["Backend<br/>validação + estado"]
    Backend --> Queue["RabbitMQ"]
    Queue --> Worker["Worker com implementação<br/>compatível instalada"]
    Deploy --> Worker
    Worker --> Result["Resultado ou falha controlada"]
    Result --> Backend
```

Este caminho é posterior e exige contrato explícito de compatibilidade, instalação, identificação de capacidades, timeout, erros e idempotência. Não representa upload livre de código pelo Modeler. A possibilidade de uma implementação instalada no worker difere do modelo HTTP materializado, que reutiliza o executor atual.

## Estados importantes da experiência

| Situação | Comportamento proposto |
|---|---|
| Sem acesso ao catálogo | Explicar a indisponibilidade sem perder o processo aberto |
| Extensão/versão ausente | Preservar os dados; impedir substituição silenciosa |
| Entrada obrigatória sem mapeamento | Apontar o campo antes de publicar |
| Referência de segredo | Mostrar o nome/referência, nunca o valor |
| Pacote com nova versão | Atualização explícita pelo autor, com revisão da configuração |
| Desktop sem backend | Manter edição XML e referências existentes; descoberta remota indisponível |
| Falha externa | Reusar tratamento operacional do runtime; sem avanço duplicado |

## Desenho interativo

O desenho da conversa permite alternar entre escolha, configuração e execução proposta. Os dados são exemplos locais. O desenho não consulta o EasyBPM nem executa integrações.

## Handoff

Fonte: objetivo autorizado pelo usuário — Extensões, Ações no Modeler e Client SDK. Decisões: manter BPMN XML, estado no backend/PostgreSQL e transporte existente; separar modelo HTTP declarativo de execução customizada. Próxima referência: [especificação da primeira fase](extensions-phase-1-spec.md). Questões e contratos finais devem ser resolvidos nessa especificação e nas issues correspondentes antes de implementar cada história.
