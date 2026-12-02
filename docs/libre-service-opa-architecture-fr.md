# Libre Service — Architecture et gestion du moteur de gouvernance OPA

**Statut :** spécification technique proposée pour implémentation — version 1.1, 2026-12-01  
**Périmètre :** politiques, bundles, décisions, exemptions, intégration, exploitation et CI/CD  
**Langue :** français · identifiants techniques en anglais

> Ce document complète `libre-service-governance-data-model.md` et `libre-service-governance-architecture-diagrams-corrected.md`. Il décrit le composant OPA et ses interfaces, sans redéfinir le modèle relationnel complet. Les procédures de migration initiale des équipes, d'inventaire et d'import massif des exemptions sont hors périmètre. Le comportement des exemptions existantes en exploitation est inclus.

## 1. Objectifs et décisions d'architecture

Libre Service est une plateforme de gestion déclarative des ressources Confluent Cloud. Un workflow client soumet le manifeste complet d'un dépôt GitHub. Governance contrôle la demande, Orchestrator calcule le diff en interne et génère le plan d'exécution nécessaire pour atteindre l'état désiré, puis Processor exécute les actions exactes du plan autorisé.

OPA (Open Policy Agent) est le moteur de décision de Governance. Il permet de modifier les règles sans recompiler le code Java et d'évaluer une même règle selon le contexte d'une équipe, d'un environnement, d'une ressource ou d'un principal.

### 1.1 Décisions retenues

| Sujet | Décision |
|---|---|
| Moteur de décision | OPA standard, Rego v1 |
| Déploiement | Un sidecar OPA par Pod Governance dans OpenShift |
| Intégration | HTTP local via Spring WebClient, aucun client Kafka dans OPA |
| Gouvernance | Deux étapes : admission du manifeste, puis autorisation du plan |
| Évaluation | Détection des violations puis décision finale avec exemptions ciblées |
| Politiques | Six bundles fonctionnels, pas un bundle par équipe |
| Source de vérité du code Rego | GitHub, publication via GitHub Actions dans Artifactory |
| Paramètres dynamiques | PostgreSQL Governance, transmis dans `input` |
| Préfixes | Entitlements gérés par Governance, plusieurs chaînes autorisées par équipe |
| Quotas | Limites globales et éventuels overrides, partitions plutôt que nombre de topics |
| Exemptions historiques | Par ressource et violation, sans introduction ni aggravation d'une violation |
| Approbations | Flowable embarqué dans Governance, OPA définit les obligations |
| État des ressources | Kafka et Orchestrator, aucun inventaire relationnel dupliqué |
| Kafka | `requests.manifest` et `response.manifest` entre Governance et Orchestrator |
| Développement | Administration locale des bundles, désactivée dans les environnements d'entreprise |

Les chemins de fichiers, noms de politiques, limites techniques et exemples de configuration suivants sont des propositions. Les règles métier réelles et les conventions de déploiement doivent être alignées sur le dépôt de code existant.

## 2. Contexte du système et responsabilités

```mermaid
flowchart LR
    C[Workflows clients GitHub] -->|REST OAuth2| G[Governance]
    ADMIN[Equipe plateforme] -->|Administration| G
    G <-->|SQL| DB[(PostgreSQL)]
    G <-->|HTTP local| A[OPA sidecar]
    G -->|requests.manifest| O[Orchestrator]
    O -->|response.manifest - plan et faits| G
    O <-->|Etat confirme| K[(Quatre topics compactes)]
    O -->|processor.request| P[Processor]
    P -->|processor.response| O
    P <-->|API ressources| CC[Confluent Cloud]
    GH[GitHub politiques] --> CI[GitHub Actions]
    CI -->|Publier les bundles| ART[Artifactory]
    A -->|Telecharger les bundles| ART
```

| Composant | Responsabilité | Ne doit pas faire |
|---|---|---|
| Governance | Authentifier, construire le contexte, coordonner OPA, résoudre les exemptions, autoriser, auditer | Maintenir un inventaire courant des ressources |
| OPA | Évaluer des documents JSON selon les politiques actives, produire findings et décision | Gérer Kafka, PostgreSQL, les tâches humaines ou exécuter des ressources |
| Flowable | Tâches humaines, quorum, échéances, historique et reprise des approbations | Redéfinir des politiques Rego |
| Orchestrator | Fournir les faits, calculer le diff en interne, générer et conserver les actions exécutables, vérifier leurs préconditions, mettre à jour l'état | Connaître les quotas autorisés, préfixes, exemptions ou règles |
| Processor | Exécuter les actions et retourner les résultats | Prendre des décisions de gouvernance |

### 2.1 Sources de données

- `teams` : identité et métadonnées des équipes.
- `teams.repositories.manifest` : configurations des dépôts.
- `resources.principals` : référentiel des principaux (group mappings, identity pools, service accounts, users).
- `teams.store` : agrégat des ressources d'une équipe, à confirmer comme état effectivement appliqué pour les décisions sensibles.
- PostgreSQL : paramètres de gouvernance, limites, exemptions, décisions, demandes, preuves d'approbation, état technique de coordination.
- GitHub/Artifactory : code Rego, données statiques, versions immuables et releases testées.

Governance demande les faits nécessaires à Orchestrator au travers du protocole existant. Elle conserve les réponses comme preuves immuables de la demande, pas comme état courant synchronisé. OPA ne lit aucun de ces systèmes directement.

### 2.2 Plan d'exécution et contexte factuel

Le **diff** est un calcul interne à Orchestrator. Le message `PLAN_PROPOSED` ne contient pas un simple rapport de différences : il contient les actions concrètes nécessaires à la convergence vers le manifeste désiré.

| Partie | Contenu |
|---|---|
| Plan exécutable (`actions[]`) | `actionId`, opération `CREATE` / `UPDATE` / `DELETE`, identité canonique de la ressource, payload exact, dépendances `dependsOn`, préconditions et ordre éventuel |
| Contexte factuel (`facts`) | `actionFacts` indexé par `actionId` avec `before` confirmé et `after` effectif, propriétaires, principaux, usage confirmé/projeté/pic, token d'état et indicateurs de complétude |

Le payload UPDATE peut être partiel. Orchestrator fournit les valeurs effectives après application du patch : OPA ne doit pas prendre l'absence d'une propriété dans le patch pour une suppression. Pour CREATE, `before` vaut `null` ; pour DELETE, `after` vaut `null`. Une ressource inchangée ne génère aucune action, mais ses faits peuvent être nécessaires aux contrôles globaux. Un champ obligatoire absent ou une opération inconnue constitue une erreur bloquante, pas une absence de violation.

Governance évalue le plan intégral, sans recalculer le diff, générer d'actions, ni retirer une action interdite. Seul Orchestrator conserve et transmet les actions exactes au Processor. Le digest couvre les paramètres, identités, dépendances et préconditions d'exécution. Une modification impose une nouvelle tentative de planification et une nouvelle décision. Les noms logiques de commandes sont `SUBMIT_MANIFEST` (PLAN) et `AUTHORIZE_PLAN` (EXECUTE), à mapper aux schémas Avro existants.

```mermaid
flowchart TD
    M[Manifeste complet] --> D[Diff interne Orchestrator]
    S[Etat confirme] --> D
    D --> ACT[Actions CREATE UPDATE DELETE]
    D --> FACT[Contexte factuel avant et apres effectif]
    ACT --> R[PLAN_PROPOSED]
    FACT --> R
    R --> G[Governance construit input OPA]
    G --> A[OPA evalue le plan integral]
    A --> Q{Decision}
    Q -->|DENY| X[Rejet du plan entier]
    Q -->|REQUIRE_APPROVAL| F[Flowable puis reevaluation]
    F --> G
    Q -->|ALLOW et APPLY| C[AUTHORIZE_PLAN]
    Q -->|ALLOW et DRY_RUN| DR[Resultat sans execution]
    C --> O[Orchestrator verifie et transmet les actions exactes]
    O --> P[Processor]
```

## 3. Fonctionnement d'OPA

OPA évalue une requête à partir de trois éléments : `input` (contexte de la requête), `data` (données de référence et documents virtuels), et modules Rego (logique). Le résultat peut être un booléen, un tableau ou un objet JSON. Libre Service définit son propre contrat structuré.

OPA ne conserve pas une session de décision entre deux appels HTTP. Il maintient cependant en mémoire les politiques et données activées. Le deuxième appel doit donc recevoir le contexte complet nécessaire à la décision.

| Élément | Exemple | Mode de mise à jour |
|---|---|---|
| Code Rego | Une création doit respecter un préfixe autorisé | Nouvelle révision de bundle |
| Donnée statique | Identifiant stable et version sémantique d'une politique | Nouvelle révision de bundle |
| Donnée dynamique | `authorizedPrefixes: ["orders.", "payments."]` | Mise à jour PostgreSQL, prochain appel OPA |
| État factuel | Partitions confirmées et projetées par le plan | Nouvelle réponse d'Orchestrator |
| Exemption | Dérogation de nom pour une incarnation précise | Administration Governance, prochain appel OPA |
| Approbation | Preuve d'une décision humaine sur un plan | Flowable et Governance, prochaine évaluation |

Un bundle est une archive de politiques et éventuellement de données statiques. Ce n'est ni une base de données des équipes, ni une instance de workflow, ni un service. Un même OPA charge les six bundles et les expose via son Data API.

## 4. Organisation des six bundles

| Bundle | Racine `.manifest` | Responsabilité | Exemple de fichiers |
|---|---|---|---|
| `governance-core` | `governance/core` | Autorisation générale, contrat d'évaluation, résolution des exemptions, agrégation | `authorization.rego`, `evaluation.rego`, `exceptions.rego`, `approvals.rego` |
| `governance-manifests` | `governance/manifests` | Propriété du dépôt, portée du manifeste, conflits inter-dépôts | `ownership.rego`, `repositories.rego` |
| `governance-naming` | `governance/naming` | Syntaxe et préfixes des noms | `topics.rego`, `schemas.rego`, `identities.rego`, `connectors.rego`, `flink.rego` |
| `governance-quotas` | `governance/quotas` | Limites agrégées de consommation | `partitions.rego`, `resource_counts.rego` |
| `governance-resources` | `governance/resources` | Propriétés des ressources et rôles autorisés | `topics.rego`, `rbac.rego`, `connectors.rego`, `schemas.rego`, `identity.rego`, `flink.rego` |
| `governance-changes` | `governance/changes` | Restrictions d'opérations, risques, obligations d'approbation | `deletions.rego`, `production.rego`, `approval_requirements.rego` |

Les types de ressources pris en charge sont les topics, schemas/subjects, identity pools, service accounts, connectors, RBAC bindings et Flink statements. Une règle de nom ne s'applique que lorsqu'un nom pertinent existe pour le type de ressource. Les conventions exactes sont à inventorier dans le code actuel.

```mermaid
flowchart TD
    G[Governance OpaClient] --> E[core.evaluation]
    E --> C[core.authorization]
    E --> M[manifests]
    E --> N[naming]
    E --> Q[quotas]
    E --> R[resources]
    E --> H[changes]
    E --> X[core.exceptions]
    E --> AP[core.approvals]
    E --> D[Decision finale]
```

### 4.1 Contrat entre bundles

Chaque bundle fonctionnel expose des documents définis de manière déterministe :

- `violations` : ensemble de findings bruts, vide si aucune violation applicable.
- `approval_requirements` : ensemble d'obligations, vide si aucune.
- `deferred_checks` : contrôles reportés à une étape disposant des faits nécessaires.
- `contract_version` : version du contrat d'interface du bundle.

Les ensembles vides doivent être explicitement valides. L'absence d'un document, d'un bundle requis ou d'un champ obligatoire n'est jamais interprétée comme une liste vide autorisant l'exécution. Les règles de `core` agrègent aussi les findings d'autorisation de `core` lui-même. Les dépendances entre bundles doivent rester simples, sans cycle ni appels de fonctions personnalisées inter-bundles qui empêchent la compilation indépendante. Les dépendances par documents sont testées avec l'ensemble complet.

### 4.2 Scope des règles

| Famille | Admission `MANIFEST` | Évaluation `ACTION_PLAN` |
|---|---|---|
| Authentification / autorisation | Claims vérifiés, permissions initiales | Propriété confirmée, autorisations contextuelles |
| Structure et portée | Manifeste complet | Cohérence avec les faits et le plan |
| Nommage | Vérifications indépendantes des faits, report si legacy possible | Actions CREATE et UPDATE pertinentes avec état confirmé |
| Quotas | Contrôles préliminaires sûrs uniquement | Agrégat projeté de tous les dépôts de l'équipe |
| Configuration / RBAC | Contrôles possibles sans état | Avant/après, principaux résolus et dépendances |
| Changements destructifs | Généralement reportés | Actions réelles et approbations |

L'admission autorise la planification en lecture seule, jamais l'exécution. Pour une règle nécessitant l'état avant/après, un report est légitime à l'admission mais bloquant si le contexte requis manque encore à l'étape finale. Une politique explicitement globale peut examiner des ressources inchangées. Il ne faut pas ignorer toutes les ressources inchangées par principe.

## 5. Modèle d'une politique et conventions Rego

Une politique dispose d'un identifiant stable indépendant du nom du fichier et de la révision du bundle. Cet identifiant est utilisé par les exemptions, les audits, l'API et les tests. Ne pas réutiliser un identifiant pour un contrôle différent.

Exemple de catalogue statique `governance/naming/data.json` dans le bundle naming :

```json
{
  "catalog": {
    "TOPIC_NAMING": {
      "version": 1,
      "resourceType": "TOPIC",
      "scope": "RESOURCE_CHANGE",
      "legacyComparisonStrategy": "PRESERVE_EXACT",
      "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"]
    }
  }
}
```

Le catalogue décrit la politique, mais ne remplace pas sa logique. Une modification incompatible de la sémantique exige une nouvelle version de politique et une revue des exemptions existantes. Une interdiction non dérogeable ne peut pas être désactivée via des paramètres dynamiques ordinaires.

Exemple pédagogique Rego v1 pour la détection d'une violation de préfixe (extrait, contrat d'entrée déjà validé) :

```rego
package governance.naming

import rego.v1

valid_prefix(name) if {
    some prefix in input.configuration.authorizedPrefixes
    prefix != ""
    startswith(name, prefix)
}

grant_kinds(action) := ["PRINCIPAL_EXCEPTION"] if {
    action.operation == "CREATE"
}

grant_kinds(action) := ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"] if {
    action.operation == "UPDATE"
}

violations contains finding if {
    input.evaluation.stage == "ACTION_PLAN"
    some action in input.plan.actions
    action.resource.type == "TOPIC"
    action.operation in {"CREATE", "UPDATE"}
    effective := input.facts.actionFacts[action.actionId].after
    not valid_prefix(effective.name)
    finding := {
        "findingKey": sprintf("TOPIC_NAMING:%s:%s", [action.actionId, action.resource.key]),
        "policyId": "TOPIC_NAMING",
        "policySemanticsVersion": "1",
        "constraintKey": "AUTHORIZED_PREFIX",
        "effect": "DENY",
        "grantKindsAccepted": grant_kinds(action),
        "actionId": action.actionId,
        "resourceType": action.resource.type,
        "resourceKey": action.resource.key,
        "incarnationId": object.get(action.resource, "incarnationId", null),
        "propertyPath": "/name",
        "operation": action.operation
    }
}
```

Cet extrait suppose une validation préalable du schéma et de la couverture des faits. Il ne décide pas à lui seul d'autoriser une demande. Une absence de `actionFacts` ne doit jamais faire disparaître silencieusement un finding. La clé de finding ci-dessus est illustrative ; utiliser la convention canonique de la spécification de données. En production, les champs requis, l'identité de la ressource, les opérations et le format des préfixes doivent être validés. Une chaîne vide ne doit pas donner un accès global. Les préfixes avec séparateurs doivent être définis sans ambiguïté. `CREATE` ne peut bénéficier d'aucune exemption historique, même si le finding est éligible à une exception ordinaire distincte.

## 6. Contrat d'intégration REST

Le Data API d'OPA expose les documents Rego par leur package et leur nom. Le package `governance.core.evaluation` appartient à la racine du bundle core.

| Endpoint interne | Fonction |
|---|---|
| `POST /v1/data/governance/core/evaluation/violations` | Détecter findings bruts, obligations et contrôles reportés |
| `POST /v1/data/governance/core/evaluation/decision` | Réévaluer les règles et appliquer exemptions et preuves d'approbation |
| `GET /health` | Vérifier que le moteur répond |
| `GET /health?bundles=true` | Vérifier l'activation initiale des bundles configurés |

Les deux premiers appels utilisent `?provenance=true&strict-builtin-errors=true`. OPA renvoie alors les révisions actives dans `provenance.bundles` et les erreurs de built-ins sont fatales. Le contrôle de provenance complète les contrôles de santé, qui ne prouvent pas à eux seuls que la release attendue est active.

### 6.1 Entrée normalisée

Exemple normalisé, aligné sur la spécification de données : un UPDATE de ressource historique, un CREATE de topic et un DELETE de RBAC. Les identifiants, valeurs et payloads sont fictifs ; utiliser les types d'actions existants. Le plan et les faits sont séparés, les valeurs effectives ne sont pas recalculées par Governance.

```json
{
  "input": {
    "contractVersion": 1,
    "evaluation": {
      "id": "evaluation-uuid",
      "stage": "ACTION_PLAN",
      "time": "2026-11-26T15:00:00Z",
      "expectedPolicyRelease": "release-example"
    },
    "request": {
      "id": "request-uuid",
      "mode": "APPLY",
      "teamId": "team-A",
      "repositoryId": "repo-orders",
      "manifestDigest": "sha256:manifest-example"
    },
    "principal": {
      "issuer": "enterprise-idp",
      "subject": "workflow-service-subject",
      "authorizedTeamIds": [
        "team-A"
      ]
    },
    "configuration": {
      "teamRevision": 7,
      "authorizedPrefixes": [
        "orders.",
        "payments."
      ],
      "quotas": {
        "TOPIC_PARTITIONS": {
          "scope": "TEAM_ALL_MANAGED_RESOURCES",
          "limit": 450,
          "definitionRevision": 3
        }
      }
    },
    "facts": {
      "complete": true,
      "stateToken": {
        "opaque": "backend-token-example"
      },
      "ownership": {
        "teamId": "team-A",
        "repositoryId": "repo-orders",
        "ownerTeamId": "team-A"
      },
      "principals": [
        {
          "principalId": "sa-123",
          "type": "SERVICE_ACCOUNT",
          "ownerTeamId": "team-A"
        }
      ],
      "actionFacts": {
        "action-001": {
          "before": {
            "name": "legacy-orders",
            "partitions": 6,
            "configuration": {
              "retention.ms": 604800000
            }
          },
          "after": {
            "name": "legacy-orders",
            "partitions": 6,
            "configuration": {
              "retention.ms": 259200000
            }
          }
        },
        "action-002": {
          "before": null,
          "after": {
            "name": "orders.events",
            "partitions": 12
          }
        },
        "action-003": {
          "before": {
            "role": "DeveloperRead",
            "principalId": "sa-123",
            "resourcePattern": "orders.old"
          },
          "after": null
        }
      },
      "usage": {
        "TOPIC_PARTITIONS": {
          "scope": "TEAM_ALL_MANAGED_RESOURCES",
          "before": 120,
          "after": 132,
          "executionPeak": 132
        }
      }
    },
    "plan": {
      "id": "backend-plan-example",
      "digest": "sha256:plan-example",
      "actions": [
        {
          "actionId": "action-001",
          "operation": "UPDATE",
          "resource": {
            "type": "TOPIC",
            "key": "lkc-123/legacy-orders",
            "incarnationId": "existing-incarnation"
          },
          "payload": {
            "configuration": {
              "retention.ms": 259200000
            }
          },
          "dependsOn": []
        },
        {
          "actionId": "action-002",
          "operation": "CREATE",
          "resource": {
            "type": "TOPIC",
            "key": "lkc-123/orders.events"
          },
          "payload": {
            "name": "orders.events",
            "partitions": 12
          },
          "dependsOn": []
        },
        {
          "actionId": "action-003",
          "operation": "DELETE",
          "resource": {
            "type": "RBAC",
            "key": "lkc-123/rbac-001",
            "incarnationId": "binding-incarnation"
          },
          "payload": {},
          "dependsOn": []
        }
      ]
    },
    "manifest": {},
    "exceptions": [],
    "resourceExemptions": [],
    "approvalEvidence": []
  }
}
```

Pour `MANIFEST`, le champ manifeste contient la demande originale ou sa projection normalisée et les faits disponibles. Pour `ACTION_PLAN`, `input.plan.actions` contient les actions exécutables et `input.facts.actionFacts` contient les valeurs confirmées et effectives par action. Le mapping Kafka vers OPA conserve l’identité et le contenu du plan. Les faits sont issus de la réponse Kafka corrélée. Les champs spécifiques à chaque étape sont décrits par des schémas JSON versionnés. Les valeurs de quotas, rôles et exemptions ne sont jamais acceptées depuis un manifeste client. `evaluation.time` est fixé côté serveur pour les deux passes. La validité temporelle est réévaluée avant l'autorisation effective.

### 6.2 Résultat de la détection

```json
{
  "result": {
    "contractVersion": 1,
    "evaluationComplete": true,
    "evaluatedPolicyGroups": [
      "core",
      "manifests",
      "naming",
      "quotas",
      "resources",
      "changes"
    ],
    "findings": [
      {
        "findingKey": "TOPIC_NAMING:action-001:lkc-123/legacy-orders",
        "policyId": "TOPIC_NAMING",
        "policySemanticsVersion": "1",
        "constraintKey": "AUTHORIZED_PREFIX",
        "effect": "DENY",
        "grantKindsAccepted": [
          "PRINCIPAL_EXCEPTION",
          "RESOURCE_LEGACY"
        ],
        "resourceType": "TOPIC",
        "resourceKey": "lkc-123/legacy-orders",
        "incarnationId": "existing-incarnation",
        "propertyPath": "/name",
        "operation": "UPDATE",
        "actionId": "action-001"
      }
    ],
    "approvalRequirements": [],
    "missingContext": []
  }
}
```

Les exemples supposent que la suppression RBAC ne requiert pas d’approbation dans cette release et que l’exemption exacte de nommage est fournie lors de la seconde passe. Les exemples de réponse omettent `provenance` pour la lisibilité, mais celle-ci est obligatoire pour le client de production. `decision_id` est facultatif côté OPA et disponible lorsque les decision logs sont activés. Governance génère son propre identifiant de décision métier.

### 6.3 Résultat final

```json
{
  "result": {
    "contractVersion": 1,
    "evaluationComplete": true,
    "outcome": "ALLOW",
    "blockingFindings": [],
    "exemptedFindings": [
      {
        "findingKey": "TOPIC_NAMING:action-001:lkc-123/legacy-orders",
        "grantKind": "RESOURCE_LEGACY",
        "grantId": "exemption-rule-uuid",
        "grantRevision": 4
      }
    ],
    "approvalRequirements": [],
    "warnings": [],
    "missingContext": []
  }
}
```

| Outcome | Sémantique |
|---|---|
| `ALLOW` | Aucun blocage applicable et aucune obligation non satisfaite. À l'admission, autorise seulement la planification |
| `DENY` | Au moins une violation bloquante après résolution des exemptions |
| `REQUIRE_APPROVAL` | Pas de violation bloquante, mais au moins une obligation humaine non satisfaite |
| `ERROR` | État technique produit par Governance si réponse absente, invalide, incohérente, indisponible ou release non autorisée |

Priorité : une erreur technique empêche l'autorisation. Une violation bloquante prime sur les approbations. La présence d'une exemption ou d'une approbation ne suffit pas à autoriser les autres findings. Un HTTP 200 sans `result` est une erreur de contrat. Aucune autorisation n'est produite à partir du seul résultat de détection.

## 7. Workflow d'évaluation en deux étapes et deux passes

Les deux concepts ne sont pas interchangeables :

- **Étape** : moment du cycle de la demande (`MANIFEST` ou `ACTION_PLAN`).
- **Passe** : appel de détection suivi de l'appel de décision, dans une même étape.

```mermaid
sequenceDiagram
    participant W as Workflow client
    participant G as Governance
    participant A as OPA
    participant O as Orchestrator
    participant P as Processor
    W->>G: POST manifeste complet
    G->>A: Evaluation MANIFEST
    A-->>G: Autorisation de planifier
    G-->>W: HTTP 202 et requestId
    G->>O: requests.manifest - SUBMIT_MANIFEST
    O->>O: Lire les etats et calculer le diff interne
    O->>O: Generer et conserver les actions executables et dependances
    O-->>G: response.manifest - PLAN_PROPOSED avec actions et faits
    G->>A: Evaluation ACTION_PLAN sur actions et faits
    A-->>G: Decision finale
    alt ALLOW et APPLY
        G->>O: requests.manifest - AUTHORIZE_PLAN
        O->>O: Verifier les preconditions du plan
        O->>P: processor.request - actions exactes autorisees
        P-->>O: processor.response
        O-->>G: response.manifest - Resultat confirme
    else REQUIRE_APPROVAL et APPLY
        G->>G: Demarrer Flowable
    else DENY ou DRY_RUN
        G->>G: Enregistrer le resultat sans execution
    end
    W->>G: GET statut de la demande
    G-->>W: Resultat et findings autorises
```

Ce diagramme abrège les refus et approbations possibles à l'admission. Un refus à cette étape termine la demande sans produire `SUBMIT_MANIFEST`. Une approbation d'admission, si requise, est liée au digest du manifeste. Un dry run rapporte les obligations sans lancer d'approbation humaine ni de commande d'exécution.

### 7.1 Détail des deux passes

```mermaid
sequenceDiagram
    participant G as PolicyEvaluationService
    participant A as OPA local
    participant DB as PostgreSQL
    G->>DB: Charger configuration et release attendue
    G->>G: Construire le contexte immuable
    G->>A: POST /violations avec provenance
    A-->>G: Findings bruts et revisions actives
    G->>G: Verifier contrat et release
    opt Findings eligibles a une exemption
        G->>DB: Recherche groupee des exemptions pertinentes
        DB-->>G: Exemptions actives et versionnees
    end
    G->>A: POST /decision avec contexte enrichi
    A-->>G: Decision et provenance
    alt Versions identiques et valides
        G->>DB: Persister evaluation et decision
    else Changement de revision ou erreur
        G->>G: Invalider la tentative et reprendre sous limite
    end
```

Le second appel reçoit le même contexte de base, pas uniquement une liste de findings déclarée par un client. OPA recalcule les règles et résout les dérogations. Une comparaison des révisions de bundles, des versions de contrat, du digest du contexte de base et de la configuration garantit que les deux passes correspondent. Toute modification des entitlements ou de la release avant l'émission de l'autorisation impose une nouvelle validation selon la politique de fraîcheur. Les résultats incomplets ne sont jamais assimilés à un succès.

Pour commencer, appeler systématiquement les deux endpoints est simple et sûr. Une optimisation à un seul appel lorsque le premier fournit un résultat final complet et validé peut être étudiée ultérieurement, sans changer les garanties.

## 8. Gestion dynamique des paramètres et des quotas

Les paramètres d'une équipe sont gérés par Governance, sans publication d'un nouveau bundle. La même règle Rego est utilisée par toutes les équipes.

```mermaid
sequenceDiagram
    participant ADM as Administrateur
    participant G as Governance
    participant DB as PostgreSQL
    participant A as OPA
    ADM->>G: Modifier les prefixes ou une allocation
    G->>DB: Charger la configuration courante
    G->>A: Evaluer la modification administrative
    A-->>G: Decision
    G->>DB: Transaction avec version et audit
    G-->>ADM: Configuration enregistree
    Note over G,A: Le prochain appel utilise la nouvelle configuration
```

Les modifications sensibles doivent être contrôlées : conflits de préfixes entre équipes, révocation d'un préfixe utilisé, baisse de quota sous la consommation confirmée. Le contrôle de concurrence et les requêtes factuelles d'Orchestrator sont à coordonner avec l'activation de la nouvelle configuration. Les approbations éventuellement exigées sont gérées par Flowable.

### 8.1 Quota de partitions

La limite porte sur la somme des partitions de topics d'une équipe, tous ses dépôts confondus, et non sur le nombre de topics. Governance fournit la limite effective et Orchestrator fournit la consommation actuelle/projetée. Un quota par défaut initial est déterminé par inventaire, selon le maximum constaté des équipes. Pas d'exemption historique de quota prévue dans cette stratégie.

| Champ | Source | Exemple |
|---|---|---|
| Limite effective | Override actif ou valeur globale Governance | 450 |
| Usage confirmé | Orchestrator | 300 |
| Usage projeté | Orchestrator selon les actions du plan | 330 |
| Décision | OPA | Conforme |

Les métriques pour les autres types de ressources restent à valider. Une limite absente pour une métrique obligatoire ou un usage inconnu n'est pas une limite infinie. Il faut tenir compte des opérations simultanées et du risque d'une création qui réussit alors qu'une suppression libérant de la capacité échoue. L'ordre d'exécution, les préconditions techniques ou le contrôle conservateur du pic d'usage doivent empêcher ce dépassement. Le coordinateur Governance sérialise initialement les apply par équipe. Si une opération implique un périmètre partagé entre équipes, ce verrou seul ne suffit pas.

## 9. Exceptions et exemptions en exploitation

| Type | Sujet | Effet |
|---|---|---|
| `PRINCIPAL_EXCEPTION` | Principal, équipe, environnement, politique, ressource/opération | Déviation explicitement accordée, bornée et révocable |
| `RESOURCE_LEGACY` | Équipe, type, identité canonique et incarnation de la ressource, politique et propriété | Maintien ou réduction d'une violation historique uniquement |
| Override de quota | Équipe et métrique | Nouvelle allocation, pas un contournement implicite de règle |

Le dépôt d'origine peut être conservé à des fins d'audit, mais une exemption legacy n'est pas dépendante du dépôt courant si une ressource change de dépôt au sein de la même équipe. Aucun transfert entre équipes ne conserve automatiquement une exemption. La clé d'incarnation doit distinguer une ressource supprimée et recréée sous le même nom.

### 9.1 Sélection ciblée des exemptions

À partir des findings de la première passe, Governance construit des clés de recherche comportant `teamId`, environnement, type, `resourceKey`, `incarnationId`, `policyId`, `policySemanticsVersion`, `constraintKey` et `propertyPath`. Elle effectue une recherche groupée PostgreSQL sur les enregistrements actifs et sélectionne aussi les exceptions ordinaires susceptibles de correspondre au principal et au scope. Les sélecteurs ordinaires sont normalisés, leur sémantique est explicite et le moteur vérifie la portée exacte.

Exemple de contexte enrichi avec une seule exemption (les autres champs d'entrée sont conservés) :

```json
{
  "resourceExemptions": [
    {
      "id": "exemption-rule-uuid",
      "type": "RESOURCE_LEGACY",
      "teamId": "team-A",
      "environmentId": "env-prod",
      "resourceType": "TOPIC",
      "resourceKey": "lkc-123/legacy-orders",
      "incarnationId": "existing-incarnation",
      "policyId": "TOPIC_NAMING",
      "policySemanticsVersion": "1",
      "constraintKey": "AUTHORIZED_PREFIX",
      "propertyPath": "/name",
      "status": "ACTIVE",
      "revision": 4,
      "toleratedCondition": "legacy-orders"
    }
  ]
}
```

La sélection SQL réduit le volume, mais ne constitue pas la décision. `actionId` identifie le finding dans une tentative de plan ; la recherche d’exemption porte sur l’incarnation de la ressource et la contrainte, non sur cet identifiant temporaire. OPA vérifie le scope, l'état, la temporalité, l'opération, la stratégie et l'éligibilité. Une exemption ne peut jamais annuler une règle non dérogeable. Une exception ordinaire ne couvre pas automatiquement une obligation d'approbation.

### 9.2 Progressive compliance

| Stratégie | Exemple | Comportement |
|---|---|---|
| `PRESERVE_EXACT` | Nom non conforme | Tolérer exactement la valeur historique autorisée |
| `MAXIMUM_BOUND` | Limite supérieure de rétention | Tolérer une diminution ou stabilité de l'excès |
| `MINIMUM_BOUND` | Minimum de sécurité autorisé à être exempté | Tolérer une amélioration ou stabilité |
| `PERMISSION_SUBSET` | Ensemble d'autorisations historiques | Permettre de retirer des privilèges, jamais de les étendre |
| `NOT_EXEMPTABLE` | Interdiction de sécurité absolue | Aucun bypass |

OPA compare le `before` confirmé, le `after` proposé et la borne d'entitlement historique. Pour une limite supérieure, l'excès proposé ne doit pas dépasser ni l'excès courant ni la borne encore autorisée. Si le contexte avant/après manque, ne pas appliquer l'exemption. Une nouvelle violation ou un `CREATE` non conforme ne bénéficie pas du grandfathering.

Exemple : rétention historique de 30 jours, limite de 7 jours. 30 → 20 est autorisable, 20 → 25 est refusé, 20 → 7 est autorisable et permet de retirer l'exemption après confirmation.

```mermaid
sequenceDiagram
    participant O as Orchestrator
    participant G as Governance
    participant A as OPA
    participant DB as PostgreSQL
    O-->>G: Action UPDATE retention 20 jours et fait avant 30 jours
    G->>A: Detecter violation retention
    A-->>G: Finding exemptable
    G->>DB: Rechercher exemption exacte
    DB-->>G: Borne active de 30 jours
    G->>A: Evaluer before after et exemption
    A-->>G: ALLOW si aucun autre blocage
    G->>O: AUTHORIZE_PLAN avec plan exact
    O-->>G: Resultat confirme de la ressource
    G->>DB: Resserrer la borne a 20 jours et auditer
    Note over G,DB: Un futur retour a 25 jours est interdit
```

Le résultat confirmé est corrélé par `actionId` et incarnation de ressource. Le dernier changement de borne ou la retraite de l'exemption doit être enregistré uniquement à partir d'un résultat confirmé, y compris dans un résultat partiel. La demande autorisée n'est pas une preuve de succès. Un résultat inconnu est traité en récupération. Le resserrement et le traitement idempotent du résultat sont coordonnés avec la libération du slot d'exécution de l'équipe. La base ne conserve que l'entitlement minimal, pas un miroir des propriétés courantes de la ressource.

### 9.3 Volumétrie

Pour une équipe disposant de milliers d'exemptions, ne pas les transmettre toutes. Évaluer les actions exécutables proposées et les faits nécessaires, résoudre les findings pertinents en bulk, indexer les identités et politiques, et fixer des limites d'entrée/sortie mesurées. Les politiques globales sont évaluées sur un contexte global suffisant. Une éventuelle segmentation des contrôles locaux ne doit pas transformer un plan unique en plusieurs autorisations indépendantes. Un dépassement de limite ne doit jamais tronquer silencieusement des findings.

## 10. Approbations avec Flowable

OPA produit des obligations structurées, pas des tâches humaines. Exemple de résultat (extrait) :

```json
{
  "outcome": "REQUIRE_APPROVAL",
  "approvalRequirements": [
    {
      "requirementId": "PROD_TOPIC_DELETE",
      "requirementVersion": 1,
      "eligibleGroups": ["PLATFORM_ADMIN"],
      "quorum": 2,
      "requesterMayApprove": false,
      "expiresAfterSeconds": 86400,
      "target": {
        "kind": "PLAN",
        "manifestDigest": "sha256:manifest-example",
        "planDigest": "sha256:plan-example"
      }
    }
  ]
}
```

Flowable prend en charge l'affectation, l'attente, les échéances, les votes et l'historique. Governance vérifie les droits réels des approbateurs, l'unicité des votes, les preuves et le lien avec la cible. Le BPMN ne réimplémente pas les règles de gouvernance. Les valeurs d'exemple (quorum et échéance) ne constituent pas une décision métier validée.

```mermaid
sequenceDiagram
    participant G as Governance
    participant A as OPA
    participant F as Flowable
    participant H as Approbateur
    participant O as Orchestrator
    G->>A: Decision ACTION_PLAN
    A-->>G: REQUIRE_APPROVAL et obligations
    G->>F: Creer instance liee au digest
    F-->>H: Tache humaine
    H->>G: Soumettre decision authentifiee
    G->>F: Completer la tache
    F-->>G: Quorum satisfait
    G->>O: Obtenir un plan et contexte frais si necessaire
    O-->>G: Plan et token courant
    G->>A: Reevaluation avec preuves verifiees
    alt ALLOW et cible inchangee
        G->>O: AUTHORIZE_PLAN du plan exact
    else Cible ou obligations modifiees
        G->>F: Nouvelle approbation si necessaire
    else DENY ou erreur
        G->>G: Rejeter ou recuperer sans execution
    end
```

La preuve d'approbation fournie à OPA contient la cible exacte, les identifiants d'obligations, leur version, l'identité des approbateurs et les dates vérifiées par Governance. Elle satisfait uniquement les obligations correspondantes. Une replanification peut conserver une approbation seulement si la cible et toutes les conditions d'approbation restent identiques selon un contrat explicite. Sinon, nouvelle approbation. Une expiration ou un rejet met fin à l'autorisation concernée.

## 11. Architecture Java et coordination asynchrone

Proposition de découpage, à adapter au projet existant :

```text
governance/
  application/evaluation/
    PolicyEvaluationService.java
    PolicyContextBuilder.java
    EvaluationRevisionGuard.java
    DecisionRouter.java
  domain/policy/
    PolicyEvaluationContext.java
    PolicyFinding.java
    PolicyDecision.java
    PolicyRelease.java
  application/exemption/
    ExemptionResolver.java
  infrastructure/opa/
    OpaClient.java
    OpaWebClient.java
    OpaResponse.java
    OpaReadinessIndicator.java
  infrastructure/kafka/
    ManifestResponseConsumer.java
    ManifestEventHandlerRegistry.java
  workflow/
    FlowableApprovalService.java
```

```java
public interface OpaClient {
    Mono<DetectionResult> detectViolations(PolicyEvaluationContext context);
    Mono<PolicyDecision> evaluateDecision(PolicyEvaluationContext context);
}
```

Les DTO transport contiennent aussi `provenance` et les métadonnées de réponse. Le `PolicyEvaluationService` capture le contexte de base, appelle OPA, résout les exemptions, effectue la seconde passe et vérifie les révisions. `DecisionRouter` transforme la décision métier en commande durable, rejet, résultat dry run ou démarrage d'approbation. Aucun seuil ni règle d'exception spécifique n'est codé en dur dans ce routeur.

```mermaid
sequenceDiagram
    participant K as response.manifest
    participant C as Kafka Consumer
    participant DB as PostgreSQL
    participant W as Worker Governance
    participant A as OPA
    participant P as Outbox Publisher
    K->>C: PLAN_PROPOSED
    C->>DB: Transaction inbox et travail durable
    DB-->>C: Commit
    C->>K: Commit offset contigu traite
    C->>W: Signal de travail disponible
    W->>DB: Claim du travail et contexte
    W->>A: Evaluation en deux passes
    A-->>W: Decision finale
    W->>DB: Transaction decision et prochaine etape
    opt Autorisation APPLY
        P->>DB: Lire commande outbox
        P->>P: Publier AUTHORIZE_PLAN sur requests.manifest
        P->>DB: Enregistrer acknowledgement Kafka
    end
```

Un appel WebClient ne doit pas maintenir l'exécution entière en mémoire. Le worker reprend une demande par `requestId`, `planId` et tentative. Le signal immédiat est une optimisation, le travail durable permet la récupération après crash et le balayage de secours. Le consommateur natif Kafka ne doit pas être bloqué pendant un appel OPA ou une approbation. JDBC et Kafka bloquants utilisent des threads dédiés, pas les event loops WebFlux. Les offsets ne sont validés qu'après écriture durable et dans l'ordre des partitions. Les commandes sont idempotentes, car un crash entre ACK Kafka et marquage outbox peut produire un doublon.

Le plan reste lié au digest et au token d'état. Governance n’altère jamais la liste des actions, les paramètres ou les dépendances. Un plan refusé est rejeté dans son ensemble. Un plan modifié ou périmé doit être régénéré par Orchestrator, puis réévalué. Orchestrator effectue uniquement les vérifications génériques de fraîcheur et d'intégrité avant dispatch. Governance conserve la responsabilité de décision. Un apply sérialisé par équipe et un état d'exécution inconnue bloquant la libération du slot évitent des autorisations concurrentes incompatibles.

## 12. Structure du dépôt de politiques

Recommandation : dépôt GitHub dédié pour le cycle de vie indépendant des règles, contrat JSON partagé ou publié comme artefact versionné. Un monorepo reste possible si les responsables le préfèrent.

```text
libre-service-governance-policies/
  bundles/
    core/
      .manifest
      policies/evaluation.rego
      policies/exceptions.rego
      policies/authorization.rego
      governance/core/data.json
    manifests/
      .manifest
      policies/ownership.rego
    naming/
      .manifest
      policies/topics.rego
      governance/naming/data.json
    quotas/
      .manifest
      policies/partitions.rego
    resources/
      .manifest
      policies/rbac.rego
    changes/
      .manifest
      policies/approvals.rego
  contracts/
    input-v1.schema.json
    detection-v1.schema.json
    decision-v1.schema.json
  tests/
    unit/
    integration/
    fixtures/
  scripts/
    validate-bundles.sh
    build-bundles.sh
    publish-bundles.sh
    verify-release.sh
  .github/workflows/
    validate-policies.yml
    publish-bundles.yml
    promote-release.yml
    verify-activation.yml
    rollback-release.yml
```

Les fichiers `data.json` ou `data.yaml` sont chargés selon leur emplacement dans l'arborescence de l'archive. Un fichier arbitraire `limits.json` n'est pas automatiquement chargé comme donnée de bundle. Les tests et fixtures ne doivent pas être embarqués dans les archives de production. Chaque bundle contient une seule `.manifest` à sa racine.

Exemple de `.manifest` naming :

```json
{
  "revision": "naming-commit-example",
  "rego_version": 1,
  "roots": ["governance/naming"]
}
```

Les racines des six bundles sont disjointes. Ne pas utiliser `governance` comme racine du core, car elle engloberait les cinq autres. La validation CI doit vérifier les chevauchements entre archives, même si OPA vérifie certaines contraintes à l'intérieur de chaque bundle.

## 13. Build, tests et publication des bundles

Les outils de CI et l'image runtime doivent utiliser une version OPA épinglée et compatible Rego v1. Les exemples de commandes sont à adapter à l'environnement de build. Pas de compilation Wasm ou d'optimisation inter-bundles pour la première version.

```bash
# Validation de l'ensemble des modules avec leurs dépendances
opa check --strict -b bundles/core -b bundles/manifests -b bundles/naming \
  -b bundles/quotas -b bundles/resources -b bundles/changes

# Tests Rego sur les répertoires de politiques et de tests.
# Préparer un répertoire de test qui ne charge pas les fixtures JSON comme data globales.
opa test --verbose --fail-on-empty ./test-workspace

# Construction indépendante d'un bundle source
opa build -b bundles/naming -o dist/governance-naming.tar.gz

tar -tzf dist/governance-naming.tar.gz
sha256sum dist/governance-naming.tar.gz
```

Le script génère la révision de `.manifest` avant construction, vérifie le contenu produit et signe l'archive de production via les fonctions de signature OPA. La clé privée reste dans le système de secrets du CI, la clé publique est fournie au runtime. Les options exactes de signature sont à valider sur la version épinglée. Un build indépendant doit compiler sans dépendance à une fonction absente. Si un document inter-bundle nécessite un contexte complet, vérifier également le set complet au build et au démarrage du serveur. Ne pas publier un bundle partiellement compilé ou des stubs de test.

### 13.1 Workflows GitHub Actions

| Workflow | Déclencheur | Entrées | Résultat et contrôles |
|---|---|---|---|
| `validate-policies.yml` | Pull request | Diff des fichiers, contrats | Syntaxe stricte, tests unitaires et transverses, roots disjoints, catalogue, scans, tests de compatibilité |
| `publish-bundles.yml` | Merge approuvé ou release | SHA Git, set précédent | Bundles changés signés, checksums, révisions, release candidate immuable |
| `promote-release.yml` | Déclenchement manuel / release approuvée | Release ID, environnement | Promotion des artefacts déjà testés, aucune recompilation |
| `verify-activation.yml` | Après promotion ou déploiement | Release attendue, namespace | Vérification de chaque Pod, provenance et smoke tests |
| `rollback-release.yml` | Intervention autorisée | Release précédente approuvée | Restauration de références, vérification des révisions et tests |

La détection de bundles modifiés optimise le build, mais les tests de contrat sur le set complet sont obligatoires. Les environnements GitHub protégés contrôlent les promotions. Les secrets Artifactory et OpenShift ne sont pas stockés dans Git. Les workflows utilisent des versions ou SHA épinglés et les droits minimaux.

```mermaid
sequenceDiagram
    participant D as Developpeur politique
    participant GH as GitHub
    participant CI as GitHub Actions
    participant AR as Artifactory
    D->>GH: Pull request Rego
    GH->>CI: Validation PR
    CI->>CI: Check strict et tests des six bundles
    CI-->>GH: Statut de validation
    D->>GH: Merge apres revue
    GH->>CI: Build et publication
    CI->>CI: Revisions immuables et signatures
    CI->>AR: Publier les artefacts modifies
    CI->>AR: Publier le manifeste de release complet
    CI-->>GH: Release candidate disponible
```

## 14. Artifactory et cohérence des releases

### 14.1 Stockage proposé

```text
opa-bundles/
  artifacts/
    governance-core/<revision>/bundle.tar.gz
    governance-manifests/<revision>/bundle.tar.gz
    governance-naming/<revision>/bundle.tar.gz
    governance-quotas/<revision>/bundle.tar.gz
    governance-resources/<revision>/bundle.tar.gz
    governance-changes/<revision>/bundle.tar.gz
  releases/<release-id>/release.json
  channels/<environment>/core.tar.gz
  channels/<environment>/manifests.tar.gz
  channels/<environment>/naming.tar.gz
  channels/<environment>/quotas.tar.gz
  channels/<environment>/resources.tar.gz
  channels/<environment>/changes.tar.gz
```

Les `artifacts` sont immuables, les `channels` sont des copies sélectionnées des artefacts signés, explicitement mises à jour par CI/CD. Il ne s'agit pas d'un mécanisme `current` natif supposé d'Artifactory. Valider la possibilité d'écraser les chemins de distribution, les ETags, les permissions et la séparation des dépôts immuables et mutables. À défaut, utiliser les références immuables par release dans une configuration déployée via OpenShift.

Exemple de manifeste de release (les checksums doivent être générés réellement) :

```json
{
  "releaseId": "release-2026-001",
  "contractVersion": 1,
  "bundles": {
    "core": {"revision": "core-r1", "sha256": "example-core"},
    "manifests": {"revision": "manifests-r1", "sha256": "example-manifests"},
    "naming": {"revision": "naming-r3", "sha256": "example-naming"},
    "quotas": {"revision": "quotas-r1", "sha256": "example-quotas"},
    "resources": {"revision": "resources-r2", "sha256": "example-resources"},
    "changes": {"revision": "changes-r1", "sha256": "example-changes"}
  }
}
```

Les six noms sont les mêmes que les clés dans `opa-config.yaml`, donc dans `provenance.bundles`. Governance connaît le manifeste approuvé attendu, chargé via un mécanisme de contrôle de release authentifié et audité. Une comparaison exacte du set actif est requise. La provenance identifie la révision déclarée, pas le checksum de l'archive : l'intégrité repose aussi sur la vérification de signature, les artefacts immuables et le CI.

### 14.2 Promotion sans redéploiement Java

Pour obtenir les mises à jour à chaud, utiliser les chemins de distribution stables du canal. OPA télécharge les archives individuellement. Aucun ordre d'activation inter-bundle ni simultanéité entre Pods n'est garanti. Le contrôle de release doit empêcher les décisions basées sur un mélange non testé.

Protocole recommandé pour commencer (privilégie la sûreté à une disponibilité continue) :

1. Verrouiller la promotion par environnement et valider la release candidate.
2. Mettre le contrôle d'autorisation Governance en mode `PROMOTING` dans un référentiel partagé. Bloquer l'émission de nouvelles autorisations, y compris les commandes outbox non encore libérées. Conserver la réception Kafka et le traitement des résultats.
3. Attendre ou réconcilier les autorisations déjà émises selon la stratégie de cutover. Une commande Kafka déjà publiée ne peut pas être annulée simplement en changeant OPA.
4. Copier les six références sélectionnées vers les canaux, ou seulement celles modifiées, sans reconstruire les archives.
5. Vérifier l'activation de la release candidate sur les sidecars, avec les smoke tests exécutés en mode non autorisant.
6. Basculer atomiquement la release attendue et le mode `ACTIVE` dans le référentiel Governance, puis réactiver les évaluations. Chaque appel vérifie encore sa propre provenance locale.
7. Revalider les demandes en attente, les approbations et les autorisations non émises selon le nouveau contexte. Si échec, conserver le blocage ou effectuer un rollback contrôlé.

Le verrou de promotion et l'émission des commandes doivent partager un mécanisme de fencing ou de drainage explicite : une simple lecture du flag avant un envoi réseau ne suffit pas à garantir une coupure stricte. Définir le point de linéarisation de la publication et les opérations déjà engagées.

```mermaid
sequenceDiagram
    participant CI as Promotion GitHub Actions
    participant G as Controle de release Governance
    participant AR as Artifactory
    participant A1 as OPA Pod 1
    participant A2 as OPA Pod 2
    CI->>G: Passer en PROMOTING
    G-->>CI: Emissions bloquees ou drainees
    CI->>AR: Mettre a jour les canaux signes
    par Telechargements independants
        A1->>AR: Poll des six bundles
        AR-->>A1: Archives selectionnees
    and Autre replica
        A2->>AR: Poll des six bundles
        AR-->>A2: Archives selectionnees
    end
    CI->>G: Verifier chaque provenance et smoke test
    alt Set valide sur les replicas controles
        CI->>G: Activer la release approuvee
        G-->>CI: ACTIVE
    else Erreur ou delai depasse
        CI->>G: Maintenir blocage et traiter rollback
    end
```

Les réplicas ajoutés ultérieurement doivent eux aussi vérifier la release avant de traiter du travail autorisant. L'indisponibilité Artifactory peut laisser la dernière release valide en mémoire. Son utilisation n'est autorisée que si elle reste approuvée et respecte la politique de fraîcheur. Définir explicitement le délai maximal de désynchronisation et les alertes. Un rollback est une nouvelle promotion contrôlée vers un set complet testé, pas une modification des archives historiques.

Alternative : référencer les six chemins immuables dans le ConfigMap de déploiement et faire un rollout du Pod. Aucun rebuild Java n'est nécessaire, mais la mise à jour implique un redémarrage des containers. Cette alternative est plus simple si les canaux mutables ne sont pas autorisés. Pour une disponibilité continue lors des changements incompatibles, envisager plus tard une bascule blue/green avec release épinglée et fencing. Ne pas implémenter les trois stratégies dès la V1.

## 15. Configuration OPA et déploiement OpenShift

### 15.1 Exemple `opa-config.yaml`

```yaml
services:
  artifactory:
    url: "${OPA_ARTIFACTORY_BASE_URL}"
    credentials:
      bearer:
        token_path: /var/run/secrets/opa/artifactory-token
    response_header_timeout_seconds: 5

keys:
  bundle-verification:
    algorithm: RS256
    key: "${OPA_BUNDLE_PUBLIC_KEY}"

bundles:
  core:
    service: artifactory
    resource: "channels/${OPA_ENVIRONMENT}/core.tar.gz"
    polling: {min_delay_seconds: 15, max_delay_seconds: 30}
    signing: {keyid: bundle-verification}
  manifests:
    service: artifactory
    resource: "channels/${OPA_ENVIRONMENT}/manifests.tar.gz"
    polling: {min_delay_seconds: 15, max_delay_seconds: 30}
    signing: {keyid: bundle-verification}
  naming:
    service: artifactory
    resource: "channels/${OPA_ENVIRONMENT}/naming.tar.gz"
    polling: {min_delay_seconds: 15, max_delay_seconds: 30}
    signing: {keyid: bundle-verification}
  quotas:
    service: artifactory
    resource: "channels/${OPA_ENVIRONMENT}/quotas.tar.gz"
    polling: {min_delay_seconds: 15, max_delay_seconds: 30}
    signing: {keyid: bundle-verification}
  resources:
    service: artifactory
    resource: "channels/${OPA_ENVIRONMENT}/resources.tar.gz"
    polling: {min_delay_seconds: 15, max_delay_seconds: 30}
    signing: {keyid: bundle-verification}
  changes:
    service: artifactory
    resource: "channels/${OPA_ENVIRONMENT}/changes.tar.gz"
    polling: {min_delay_seconds: 15, max_delay_seconds: 30}
    signing: {keyid: bundle-verification}
```

Le chemin du dépôt Artifactory est inclus dans `OPA_ARTIFACTORY_BASE_URL` avec une convention de slash testée. Les valeurs d'environnement sont injectées au démarrage. Le token monté en fichier est relu par OPA lors des requêtes au service. Les intervalles de polling sont des propositions, pas une garantie de propagation. Configurer TLS et CA interne si requis. En production, la section `signing` de chaque bundle impose la vérification, la déclaration de clés seule n'est pas suffisante. Tester la rotation des clés et des credentials.

### 15.2 Pod et réseau

```mermaid
flowchart LR
    U[Clients] --> ROUTE[OpenShift Route Governance]
    ROUTE --> SVC[Service Governance]
    subgraph POD[Pod Governance]
        G[Spring Boot et Flowable]
        A[OPA sidecar]
        G <-->|127.0.0.1:8181| A
    end
    SVC --> G
    G <-->|SQL| DB[(PostgreSQL)]
    G <-->|Kafka| K[(Topics request et response)]
    A -->|HTTPS| AR[Artifactory]
    CM[ConfigMap et secrets montes] --> A
```

Commande OPA proposée :

```bash
opa run --server --addr=127.0.0.1:8181 --config-file=/etc/opa/opa-config.yaml
```

Extrait Kubernetes/OpenShift illustratif, à intégrer au Deployment existant (images fictives à remplacer par des digests autorisés) :

```yaml
spec:
  template:
    spec:
      containers:
        - name: governance
          image: registry.example/governance:approved-version
          env:
            - name: OPA_BASE_URL
              value: http://127.0.0.1:8181
          ports:
            - name: http
              containerPort: 8080
          readinessProbe:
            httpGet:
              path: /actuator/health/readiness
              port: http
        - name: opa
          image: registry.example/opa:approved-version
          args: ["run", "--server", "--addr=127.0.0.1:8181", "--config-file=/etc/opa/opa-config.yaml"]
          securityContext:
            allowPrivilegeEscalation: false
            runAsNonRoot: true
            readOnlyRootFilesystem: true
            capabilities:
              drop: ["ALL"]
          resources:
            requests: {cpu: 100m, memory: 128Mi}
            limits: {cpu: "1", memory: 512Mi}
          volumeMounts:
            - name: opa-config
              mountPath: /etc/opa
              readOnly: true
            - name: opa-artifactory-token
              mountPath: /var/run/secrets/opa
              readOnly: true
      volumes:
        - name: opa-config
          configMap:
            name: governance-opa-config
        - name: opa-artifactory-token
          secret:
            secretName: governance-opa-artifactory
```

Ce fragment n'est pas un manifest déployable complet : il manque notamment les variables d'environnement de configuration, le Service, la Route, la politique réseau, les probes de liveness, les ressources Governance et les contraintes de scheduling. Les ressources OPA sont indicatives, à dimensionner par benchmark. Vérifier l'image avec un UID arbitraire autorisé par la SCC restricted-v2 (ou SCC réellement utilisée). Pour la persistance optionnelle des bundles, configurer `persist: true` et un volume accessible via `persistence_directory` ; un `emptyDir` ne survit pas à la suppression du Pod. Le fonctionnement nominal ne dépend pas de cette persistance.

Ne créer aucun Service ou Route pour OPA. La boucle locale ne sépare pas les containers d'un même Pod : considérer leur frontière de confiance commune. Le réseau doit autoriser Artifactory en sortie et empêcher les accès non nécessaires. Interdire les API d'administration OPA en dehors du chemin de développement contrôlé. Si nécessaire, ajouter une politique d'autorisation de l'API OPA et tester les endpoints de santé et d'évaluation.

### 15.3 Probes, disponibilité et activation

- Liveness : vérifier le fonctionnement du processus, pas la disponibilité d'Artifactory. Éviter les redémarrages en boucle lors d'une panne externe.
- Readiness : vérifier OPA local, activation initiale de tous les bundles, résultat d'un contrôle de contrat et set de révisions attendu. La readiness Governance peut faire ces appels via `localhost`.
- Une probe HTTP Kubernetes standard vers le Pod IP ne peut pas joindre un OPA lié à `127.0.0.1`. Utiliser la vérification applicative ou une exec probe réellement supportée par l'image, sans supposer la présence de `curl` ou d'un shell dans une image minimale.
- Readiness HTTP ne stoppe pas automatiquement les Kafka consumers ou workers. Le garde de release est donc obligatoire au niveau applicatif, indépendamment de la probe.
- L'état de promotion ne doit pas empêcher de traiter les réponses et résultats déjà engagés. Prévoir un canal administratif de vérification authentifié accessible même lorsque les Pods ne sont pas prêts à recevoir du trafic normal.

## 16. Développement local et Admin UI

En local, conserver les mêmes packages, contrats et Data API. Seule la source de distribution change : le sidecar ou container OPA pointe vers un endpoint local servi par Governance ou un serveur léger de bundles. Docker Compose peut utiliser un réseau interne et le nom `opa` au lieu de `localhost`.

Fonctions proposées de l'Admin UI locale : consulter bundles et révisions, éditer des drafts Rego, vérifier la syntaxe, lancer les tests, construire/publier une archive, afficher la provenance de l'OPA local, tester un input JSON et revenir à une release précédente.

```mermaid
sequenceDiagram
    participant U as Admin UI locale
    participant G as Governance local
    participant B as Builder et stockage local
    participant A as OPA local
    U->>G: Enregistrer un draft Rego
    G->>B: Check et tests isoles
    alt Tests valides
        G->>B: Construire et publier une revision
        A->>B: Poll endpoint de bundle
        B-->>A: Archive
        G->>A: Verifier provenance et smoke test
        G-->>U: Revision active
    else Tests invalides
        B-->>G: Rapport de validation
        G-->>U: Draft refuse et ancienne revision conservee
    end
```

Les API d'édition/build locales sont activées par un profil explicite et ne sont pas exposées en entreprise. Le builder exécute des commandes à arguments fixes dans un environnement isolé, borné en CPU, mémoire et temps, sans interpolation shell ni accès aux secrets de production. Les tests utilisent des fixtures synthétiques. L'UI de production peut afficher l'état des bundles et gérer les paramètres/exemptions via les API Governance, mais ne modifie jamais Rego directement.

## 17. Observabilité et gestion des erreurs

| Situation | Comportement |
|---|---|
| OPA inaccessible, timeout, surcharge | Erreur technique, retry borné avec backoff, aucune autorisation |
| HTTP 200 sans `result` ou résultat mal formé | Erreur de contrat, fail closed |
| Bundle requis absent ou contrat incompatible | Bloquer les décisions, alerter |
| Révisions changées entre les deux passes | Invalider et recommencer une tentative bornée |
| Nouvelle configuration ou révocation avant autorisation | Recharger et réévaluer |
| Téléchargement/signature invalide | Ne pas autoriser une release non conforme, conserver diagnostic |
| État Orchestrator obsolète | Replanifier puis réévaluer |
| Résultat d'exécution inconnu | Récupérer et conserver la coordination de l'apply |
| Délai de retry épuisé | État technique récupérable ou rejet explicite, jamais ALLOW |

La persistance Governance conserve `requestId`, `planId`, digest de la cible et de l'input, étape, tentative, versions des six bundles, release attendue, version de configuration, findings, IDs d'exemptions appliquées, preuves d'approbation, horodatage, outcome et éventuel identifiant OPA. Conserver les snapshots nécessaires selon la politique de rétention et minimiser les données sensibles.

Métriques proposées : temps d'évaluation par étape et passe, erreurs OPA, nombre de findings et exemptions sélectionnées, taille des inputs, révision active, ancienneté des bundles, durée de promotion, backlog de travail et outbox. Ne pas utiliser des identifiants de demande ou de ressource comme labels de métriques à haute cardinalité. Les logs de décision natifs OPA sont optionnels et doivent être masqués avant toute exportation. Ils ne remplacent pas l'audit métier Governance.

## 18. Plan d'implémentation

| Phase | Travaux | Critère de sortie |
|---|---|---|
| 1. Inventaire | Localiser les validations Java, sources de paramètres et schémas Avro. Classer technique vs gouvernance | Matrice de chaque règle avec sa classe réelle, politique cible et tests |
| 2. Contrats | Définir JSON Schema, catalogue, identités stables, actions exécutables, before/after effectifs et scope des faits | Contrats versionnés, données obligatoires et erreurs documentées |
| 3. OPA local | Déployer OPA, créer les six bundles et endpoints, tests de base | Set complet chargé, appels de détection et décision vérifiés |
| 4. Règles | Transposer les validations existantes en Rego, paramètres dynamiques, quotas | Parité démontrée sur fixtures et scénarios existants |
| 5. Exemptions | Implémenter recherche bulk et progressive compliance | Aucun CREATE legacy autorisé, resserrement confirmé et audit |
| 6. Intégration | WebClient, contexte on-demand, tentatives, inbox/outbox, dry run, garde de release | Reprise après crash, corrélation Kafka et évaluation durable |
| 7. Flowable | Mapper les obligations, tâches, preuves et revalidation | Quorum et expiration vérifiés, aucun contournement d'approbation |
| 8. CI/CD politiques | Validation, build, signature, publication Artifactory, promotion et rollback | Release complète, provenance et tests sur tous les sidecars |
| 9. OpenShift | Sidecar, config/secrets, probes, sécurité, métriques | Rollout valide avec plusieurs réplicas et tests de panne |
| 10. Activation | Comparer décisions Java/OPA en shadow mode sans double émission | Parité validée, retrait progressif des règles Java de gouvernance |

La migration de données historiques est un chantier séparé. La phase de transfert des validations Java vers Rego concerne uniquement le code de contrôle. Orchestrator conserve ses validations techniques nécessaires au diff et à l'exécution fiable, pas les règles métier de gouvernance.

### 18.1 Tests et critères d'acceptation

| ID | Scénario | Attendu |
|---|---|---|
| T01 | Préfixe autorisé pour une équipe, interdit pour une autre | Même Rego, décisions différentes selon contexte |
| T02 | Ajout de préfixe par Governance | Effet au prochain contexte frais sans rebuild |
| T03 | Quota de partitions réparti entre dépôts | Contrôle sur usage agrégé et projeté |
| T04 | Deux apply concurrents dépasseraient la limite | Sérialisation ou coordination empêchant le dépassement |
| T05 | Ressource legacy inchangée avec exemption précise | Autorisée si les autres contrôles passent |
| T06 | Amélioration d'une violation historique | Autorisée, borne resserrée après succès confirmé |
| T07 | Aggravation après amélioration | Refusée |
| T08 | Suppression puis recréation de même nom | Ancienne exemption inapplicable |
| T09 | Exception expirée, révoquée ou hors scope | Inapplicable |
| T10 | Tentative de bypass d'une interdiction absolue | Refusée |
| T11 | Des milliers d'exemptions et quelques findings | Recherche groupée ciblée, aucune troncature |
| T12 | Bundle absent ou réponse sans `result` | Erreur technique bloquante |
| T13 | Deux passes avec releases différentes | Tentative invalidée |
| T14 | Mise à jour partielle de six bundles | Aucun plan autorisé avec set non approuvé |
| T15 | Archive non signée en production ou signature invalide | Activation non valide |
| T16 | OPA ou Artifactory indisponible | Comportement conforme à la politique de fraîcheur, fail closed si nécessaire |
| T17 | Obligation d'approbation satisfaite | Réévaluation avec preuve et autorisation seulement si valide |
| T18 | Plan modifié après approbation | Nouvelle évaluation et approbation si cible modifiée |
| T19 | Dry run valide | Aucun AUTHORIZE_PLAN ni tâche humaine |
| T20 | Kafka rejoue PLAN_PROPOSED ou résultat | Traitement idempotent |
| T21 | Pod arrêté pendant une évaluation | Reprise durable sans autorisation perdue ou dupliquée |
| T22 | Rollback vers release approuvée | Révisions exactes et smoke tests vérifiés |
| T23 | Réponse de plan sans faits obligatoires | Aucun bypass par absence de données |
| T24 | Tentative d'édition Rego via UI entreprise | API indisponible ou interdite |
| T25 | Resource deletion et création avec échec partiel | Capacité et exemption réconciliées d'après résultats réels |
| T26 | Nouvelle réplique pendant promotion | Aucune autorisation tant que sa release locale n'est pas approuvée |
| T27 | UPDATE partiel avec propriété non modifiée | Contrôle de la valeur effective fournie par Orchestrator, pas seulement du patch |
| T28 | Une action interdite dans un plan multiple | Rejet du plan entier, aucune suppression d’action par Governance |
| T29 | Payload ou dépendances modifiés après autorisation | Refus du dispatch, nouveau plan et nouvelle évaluation |
| T30 | Plan sans action | Contrôles globaux requis maintenus, aucun dispatch Processor |

Tests à réaliser : `opa check`, `opa test`, tests de contrat JSON, tests Java avec un vrai OPA et PostgreSQL/Kafka (Testcontainers ou équivalent), smoke tests des six archives signées, tests de charge sur grands manifests et tests de déploiement OpenShift. Vérifier les diagrammes dans le renderer Mermaid utilisé par le dépôt.

## 19. Points à confirmer avant implémentation

1. Version OPA exacte et image autorisée par l'entreprise, règles de signature et de rotation de clés.
2. Registre Artifactory générique HTTP, structure des dépôts, canaux mutables autorisés ou références immuables avec rollout.
3. Politique de fraîcheur, durée de propagation, stratégie de drainage des commandes lors des promotions et acceptabilité du blocage temporaire.
4. Contrat réel des manifests, Avro et types de ressources, identité de chaque incarnation, portée des tokens d'état et accessibilité des stores dans la topologie Kafka Streams.
5. Sémantique confirmée de `teams.store`, traitement des échecs partiels et métriques de quota autres que les partitions.
6. Catalogue final des règles, possibilités de dérogation, valeurs et scopes par environnement, droits d'administration et approbateurs.
7. Limites de taille des messages Kafka et HTTP, budgets de latence et mémoire, stratégie de rétention de preuves.
8. Dépôt de politiques dédié ou monorepo, convention de déploiement Helm/Kustomize et gestion des credentials.

Les snippets Java, Rego et YAML sont des exemples d'implémentation, non du code validé sur le dépôt privé. La stratégie de release proposée utilise des canaux Artifactory et un contrôle partagé de promotion ; elle doit être confirmée par les contraintes réelles de la plateforme. Les versions et chemins fictifs ne doivent pas être copiés tels quels en production.

## 20. Références officielles

- [OPA — Bundles](https://www.openpolicyagent.org/docs/management-bundles) : format, roots, signature, distribution.
- [OPA — Configuration](https://www.openpolicyagent.org/docs/configuration) : services, credentials, polling et configuration runtime.
- [OPA — REST API](https://www.openpolicyagent.org/docs/rest-api) : Data API, provenance, santé et erreurs.
- [OPA — CLI](https://www.openpolicyagent.org/docs/cli) : check, test, build, bench.
- [OPA — Decision logs](https://www.openpolicyagent.org/docs/management-decision-logs) : journalisation, corrélation et masquage.
- [OPA — Policy language](https://www.openpolicyagent.org/docs/policy-language) : langage Rego.

**Résumé :** GitHub définit la logique de gouvernance, Artifactory distribue les versions testées, PostgreSQL conserve les droits et les preuves, Governance orchestre les évaluations, OPA décide, Flowable gère les approbations, Orchestrator fournit les faits et Processor exécute. L'inventaire courant reste dans Kafka.
