# Plan de mise en place : microservice de Gouvernance et adaptation de l'Orchestrateur et du Processeur

Ce document ordonne le travail pour une équipe de développeurs : par quoi commencer, ce qui dépend de quoi, et ce qui
peut avancer en parallèle.

**Hypothèse de départ.** Le code de l'Orchestrateur et du Processeur existe. Le microservice de Gouvernance n'existe
pas encore. Les tâches de l'Orchestrateur et du Processeur sont des exigences tirées de
[`orchestrator-integration.md`](orchestrator-integration.md) et de [`kafka-contract.md`](kafka-contract.md) : elles
sont à confronter au code réel de ces deux services, qui n'est pas dans ce dépôt.

**Aucune durée n'est donnée.** Elle dépend de la taille de l'équipe et de l'état réel du code de l'Orchestrateur.

## 1. Vue d'ensemble

Le travail se découpe en cinq pistes qui avancent en parallèle :

| Piste | Contenu |
|---|---|
| Orchestrateur | Consommer les commandes de la Gouvernance, produire des plans immuables, exécuter uniquement ce qui est autorisé |
| Processeur | Mises à jour partielles, résultats par action, exécution idempotente |
| Gouvernance (backend) | Le microservice : API, cycle de vie des demandes, évaluation, approbations, cohérence d'exécution |
| Politiques / OPA | Les règles Rego, leurs schémas, leur publication |
| Console et plateforme | Console d'administration, environnement local, CI, Helm, exploitation |

L'Orchestrateur est sur le chemin critique du début à la fin : c'est la piste à doter en premier. Le travail du
Processeur est court et se termine en vague 1.

## 2. Vagues

Dans une vague, les colonnes avancent en parallèle. Une vague commence quand la précédente est terminée.

| Vague | Orchestrateur | Processeur | Gouvernance (backend) | Politiques / OPA | Console et plateforme |
|---|---|---|---|---|---|
| **0. Contrat** | 1 à 4 en commun, puis 5, 6 ; conception de 18 | 1 à 4 en commun ; décision 24 | 26, 27, 28, 29 | 37 (après 3) | 58, 2b |
| **1. Squelette** | 17, 7, 8, 20 | 21, 22, 23, 25 | 30, 31, 32, 35, 33, 34 | 36 (quelques règles), 38 | partie CI de 59 |
| **2. Premier bout en bout** | 12 (contrôles de base), 14, 15 | terminé | 39, 43, 45 | 40, 41 (mode local), 19 (écriture du Rego) | 55 (pages des demandes) |
| **3. Cohérence** | 9, 10, 11, 13, 12 (contrôles complets) | | 48, 49, 50, 51, 52, 53 | 36 (toutes les règles), 42 | 55 (approbations, équipes) |
| **4. Finition** | 16 | | 44, 46, 47, 54 | 41 (mode release) | 55 (reste), 56, 57, partie Helm de 59 |
| **5. Mise en service** | 60, puis 61, 62, 63 : toutes les équipes ensemble | | | | |

### Jalons

| Jalon | Quand | Ce qui est vrai |
|---|---|---|
| **M0** | fin de la vague 0 | Le contrat est figé et publié ; chaque équipe peut coder contre lui. |
| **M1** | fin de la vague 2 | Un manifeste va de la soumission à l'exécution : contrôle des politiques, plan, second contrôle, autorisation, Processeur, terminé. Sur le vrai Orchestrateur et le vrai Processeur. |
| **M2** | fin de la vague 4 | Approbations, quotas calculés sur les faits du plan, exemptions, créneau d'exécution par équipe et reprise fonctionnent. |
| **M3** | vague 5 | Les règles tournent en mode observation, puis en mode bloquant, et les règles en double sont retirées de l'Orchestrateur. |

### Ce qui peut démarrer le premier jour, sans aucune dépendance

- 26, 27, 28, 29 : le socle de la Gouvernance.
- 58 : l'environnement local.
- La conception de 18 (découpage Kafka Streams).
- Les décisions ouvertes de la section 6.

## 3. Graphe des dépendances

Une flèche pleine signifie « doit être terminé avant ». Une flèche en pointillé signifie « nécessaire pour la forme
finale, mais le travail peut commencer avant ».

```mermaid
flowchart TD
    A["A. Contrat partagé<br/>1 à 4, puis 5 et 6"]
    D["D. Socle Gouvernance<br/>26, 27, 28, 29"]
    ENV["Environnement local et simulateur<br/>58, 2b"]

    B1["B1. Orchestrateur : produire un plan<br/>17, 18, 7, 8, 20"]
    C["C. Processeur<br/>21, 22, 23, 25"]
    S37["37. Schémas d'entrée et de sortie OPA"]
    Q["File de travail, outbox, inbox, audit<br/>30, 31, 32"]

    E["E. API de soumission<br/>33, 34, 35"]
    R36["36. Bundles Rego"]
    EV["38. Évaluation en deux passes"]
    B2["B2. Orchestrateur : autoriser et exécuter<br/>12, 14, 15"]

    M1(["M1 : premier bout en bout"])

    G1["Preuves, mode observation,<br/>équipes, exceptions<br/>39, 40, 43, 45"]
    R19["19. Règles de l'Orchestrateur écrites en Rego"]
    B3["B3. Orchestrateur : faits, incarnation,<br/>jeton d'état, déduplication<br/>9, 10, 11, 13"]
    H["H. Approbations<br/>48, 49, 50"]
    I["I. Créneau d'équipe et autorisation d'exécution<br/>51, 52, 53"]

    B4["B4. Orchestrateur : commandes annexes<br/>16"]
    X["Exemptions de ressources et fraîcheur<br/>46, 47"]
    G2["44. Enregistrement des équipes"]
    R54["54. Reprise après issue inconnue"]

    UI["55. Console d'administration"]
    OPS["Publication des politiques et exploitation<br/>41, 42, 56, 57, 59"]

    T60["60. Tests de bout en bout, charge, OpenShift"]
    M61["61. Règles en mode observation"]
    M62["62. Passage en mode bloquant"]
    M63["63. Retrait des règles en double"]

    A --> B1
    A --> C
    A --> S37
    A --> Q
    A --> ENV
    D --> Q
    D --> E
    Q --> E
    S37 --> R36
    R36 --> EV
    Q --> EV
    B1 --> B2
    C --> B2

    B2 --> M1
    E --> M1
    EV --> M1

    EV --> G1
    EV --> H
    R36 --> R19
    B2 --> B3
    B3 --> I
    Q --> I
    H -.-> I
    B3 --> B4
    B3 --> X
    G1 --> X
    X -.-> I
    B4 --> G2
    G1 --> G2
    B4 --> R54
    I --> R54
    E --> UI
    R36 --> OPS

    R54 --> T60
    X --> T60
    G2 --> T60
    UI --> T60
    OPS --> T60
    T60 --> M61
    R19 --> M61
    G1 --> M61
    M61 --> M62
    M62 --> M63

    classDef orch fill:#dbeafe,stroke:#1d4ed8,color:#111827
    classDef proc fill:#fef3c7,stroke:#b45309,color:#111827
    classDef gov fill:#dcfce7,stroke:#15803d,color:#111827
    classDef pol fill:#f3e8ff,stroke:#7e22ce,color:#111827
    classDef plat fill:#f1f5f9,stroke:#475569,color:#111827
    classDef tous fill:#ffffff,stroke:#111827,color:#111827,stroke-width:2px

    class B1,B2,B3,B4 orch
    class C proc
    class D,Q,E,EV,G1,H,I,X,G2,R54 gov
    class S37,R36,R19 pol
    class ENV,UI,OPS plat
    class A,M1,T60,M61,M62,M63 tous
```

Couleurs : bleu pour l'Orchestrateur, jaune pour le Processeur, vert pour la Gouvernance, violet pour les politiques,
gris pour la console et la plateforme, blanc pour ce qui se fait toutes équipes réunies.

### Chemin critique

Contrat (1 à 4) → plan de l'Orchestrateur (8) → autorisation et exécution (12, 14, 15) → faits, jetons et
déduplication (9, 10, 11, 13) → créneau et autorisation (51, 52, 53) → reprise (54) → tests de bout en bout (60) →
migration (61, 62, 63).

Hors du chemin critique, donc utilisables pour absorber de la capacité disponible : la console (55), la chaîne de
publication des politiques (42), le mode release (41), les métriques et la rétention (56, 57).

## 4. Le simulateur d'Orchestrateur (tâche 2b)

Un simulateur qui parle le contrat permet à l'équipe Gouvernance de ne pas attendre l'Orchestrateur. Sans lui, la
Gouvernance est bloquée à partir de la vague 1 tant que l'Orchestrateur ne sait pas proposer un plan (tâche 8). Le
simulateur sert aussi de référence exécutable du comportement attendu pour l'équipe Orchestrateur.

## 5. Liste des tâches

La colonne « Dépend de » ne donne que les dépendances directes. La colonne « Vague » renvoie à la section 2.

### A. Contrat partagé (les trois équipes)

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 1 | S'accorder sur les deux topics : `requests.manifest` (Gouvernance vers Orchestrateur) et `response.manifest` (Orchestrateur vers Gouvernance), clé `teamId`, Avro, `RecordNameStrategy` | aucune | 0 |
| 2 | Créer le module partagé `contracts` : `ManifestCommand`, `ManifestEvent`, leurs charges utiles, `PlannedAction`, `PlanFacts`, `ActionResult`, et les champs d'enveloppe (`contractVersion`, `commandId`, `causationId`, `sequence`) | 1 | 0 |
| 2b | Simulateur d'Orchestrateur qui parle le contrat | 2 | 0 |
| 3 | Figer la forme d'une action : un verbe (`CREATE`, `UPDATE`, `DELETE`) et une charge utile qui nomme le `resourceType` ; une mise à jour est un patch | 1 | 0 |
| 4 | Écrire la bibliothèque commune d'empreintes (`manifestDigest`, `planDigestV2`) pour que les deux côtés calculent la même valeur | 2, 3 | 0 |
| 5 | Test de compatibilité des schémas ; s'accorder sur le niveau de compatibilité du Schema Registry et sur le propriétaire de chaque sujet | 2 | 0 |
| 6 | Définir les ACL Kafka par principal : seule la Gouvernance écrit les commandes, seul l'Orchestrateur écrit les événements | 1 | 0 |

### B. Adaptation de l'Orchestrateur

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 7 | Arrêter l'ingestion directe de `<team>.repo.manifest` (c'est le contournement de la Gouvernance) ; consommer `requests.manifest` | 2 | 1 |
| 8 | `SUBMIT_MANIFEST` : valider, comparer à l'état confirmé, construire un plan immuable, le stocker par `requestId`, publier `PLAN_PROPOSED`. Un doublon republie le même plan | 2, 3, 4, 17, 18 | 1 |
| 9 | Ajouter les faits au plan : usage de toute l'équipe (avant, après, pic d'exécution ; `TOPIC_PARTITIONS` toujours présent), propriétaire du dépôt, propriétaires des ressources, principaux, `complete` et `missing` | 8 | 3 |
| 10 | Identifiant d'incarnation d'une ressource : c'est l'identifiant que Confluent Cloud attribue à la ressource, donc il change quand elle est supprimée puis recréée. L'Orchestrateur le conserve dans l'état confirmé à partir des résultats du Processeur, le porte dans les actions des plans, et le récupère une fois auprès de Confluent Cloud pour les ressources déjà existantes | 8, 22 | 3 |
| 11 | Un jeton d'état opaque par équipe et par environnement, porté par chaque plan | 8 | 3 |
| 12 | `AUTHORIZE_PLAN` : contrôles avant envoi, dans l'ordre (plan connu, empreinte identique, identifiant de décision, pas un essai à blanc, non expiré, jeton de barrière, jeton d'état) ; sinon `PLAN_STALE` ou `MANIFEST_REJECTED` | 8 pour les contrôles de base ; 11 et 13 pour les contrôles complets | 2 puis 3 |
| 13 | Dédupliquer sur `commandId` et publier `EXECUTION_STARTED` une seule fois | 12 | 3 |
| 14 | Envoyer au Processeur les actions stockées, sans les modifier, les dépendances d'abord ; un plan vide se termine sans envoi | 12 | 2 |
| 15 | Rapprocher les statuts du Processeur action par action, mettre à jour l'état confirmé, publier `MANIFEST_COMPLETED` ou `MANIFEST_FAILED` avec les résultats par action et le nouveau jeton d'état | 14, 22 | 2 |
| 16 | `REJECT_PLAN`, `GET_PLAN_STATUS`, `GET_CONTEXT`, `REGISTER_TEAM` et les plans à blanc (dry run) | 15 | 4 |
| 17 | État confirmé par environnement (`teamId\|repoId\|environment`) | 2 | 1 |
| 18 | Découpage Kafka Streams : re-clé des commandes pour que la soumission et l'autorisation d'une demande arrivent sur la tâche qui possède les magasins des plans en attente et de l'état confirmé ; exactly-once v2 | 1 | conception en 0, réalisation en 1 |
| 19 | Écrire en Rego les règles métier que l'Orchestrateur applique aujourd'hui (nommage, rôles autorisés, limites) ; seule la validation technique reste dans l'Orchestrateur | 36 | 2 |
| 20 | Corriger les défauts connus du prototype s'ils existent dans le code réel (URL du registre non passée au serde, `EndOfBatch` lu avec le mauvais serde, comparaison exécutée deux fois, champs de `BatchState` jamais remplis) | aucune | 1 |

### C. Adaptation du Processeur

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 21 | Exécuter `TOPIC_UPDATE` comme un patch | 3 | 1 |
| 22 | Renvoyer par action : `actionId`, statut (`SUCCEEDED`, `FAILED`, `UNKNOWN`, `SKIPPED`), identifiant d'incarnation (celui que Confluent Cloud renvoie à la création) et état confirmé | 2, 3 | 1 |
| 23 | Rendre l'exécution idempotente par action, car la livraison est « au moins une fois » | aucune | 1 |
| 24 | Décider ce qui arrive aux actions dépendantes quand une dépendance échoue | décision | 0 |
| 25 | Limiter ses ACL à la lecture de `teams.changes` et à l'écriture de `request.status` | 6 | 1 |

### D. Gouvernance : socle

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 26 | Squelette Spring Boot WebFlux ; tout le JDBC sur un exécuteur borné dédié | aucune | 0 |
| 27 | PostgreSQL et Flyway : demande, historique des statuts, artefacts, tentatives de plan | 26 | 0 |
| 28 | Serveur de ressources JWT : l'identité vient uniquement de `sub`, `teams`, `environments`, `roles` | 26 | 0 |
| 29 | `RequestLifecycle` comme unique table des transitions permises, avec verrou optimiste | 27 | 0 |
| 30 | File de travail durable (`governance_work_item`) : prise avec expiration, ordre par demande, attente croissante entre essais, blocage après le nombre maximal d'essais | 27 | 1 |
| 31 | Outbox transactionnelle pour les commandes, inbox indexée par `eventId` pour les événements ; lettres mortes et quarantaine | 2, 27 | 1 |
| 32 | Table et écriture des événements d'audit | 27 | 1 |

### E. Gouvernance : soumission et API

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 33 | `POST` des manifestes avec `Idempotency-Key`, acceptation asynchrone, limites de taille, essai à blanc | 28, 30, 35 | 1 |
| 34 | Statut d'une demande, plan, constats, annulation, liste | 29 | 1 |
| 35 | Validation du manifeste et empreinte canonique | 4 | 1 |

### F. Politiques et OPA

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 36 | Six bundles Rego (`core`, `manifests`, `naming`, `quotas`, `resources`, `changes`) avec leur catalogue et leur version de contrat | 37 ; les règles de quota ont besoin de 9 | 1 puis 3 |
| 37 | Schémas JSON de l'entrée et du résultat (contrat 4.0) et test de contrat côté Gouvernance | 3 | 0 |
| 38 | Évaluation en deux passes (détection, puis décision finale avec les dérogations) ; refus en cas d'erreur technique | 30, 36 | 1 |
| 39 | Preuves de chaque évaluation : entrée, les deux résultats bruts, constats avec leur traitement | 38 | 2 |
| 40 | Mode observation (shadow) par politique | 38 | 2 |
| 41 | Gestion des versions de politiques : mode local (dépôt, activation, retour arrière) et mode release (bundles signés depuis Artifactory, OPA en sidecar, fichier de release) | 36 | 2 (local), 4 (release) |
| 42 | Chaîne du dépôt des politiques : validation, publication, promotion, vérification, retour arrière | 36 | 3 |

### G. Gouvernance des équipes et dérogations

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 43 | Profil d'équipe, préfixes autorisés, définitions de quotas et surcharges, versionnés avec `If-Match` | 27 ; l'application des quotas a besoin de 9 | 2 |
| 44 | Enregistrement d'une équipe par `REGISTER_TEAM` | 16, 43 | 4 |
| 45 | Exceptions ciblées (création, révocation, expiration) | 38 | 2 |
| 46 | Exemptions des ressources héritées, dont le cycle de vie suit les résultats confirmés | 10, 15, 22, 39 | 4 |
| 47 | Contrôle de fraîcheur des dérogations avant d'émettre une autorisation | 45, 46 | 4 |

### H. Approbations

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 48 | Flowable embarqué : deux processus (manifeste, plan d'actions), minuterie d'échéance, annulation | 38 | 3 |
| 49 | Dossiers d'approbation construits à partir des exigences renvoyées par OPA ; votes avec quorum et séparation des tâches | 48 | 3 |
| 50 | Artefact de preuve d'approbation, puis nouvelle évaluation par OPA avant toute libération | 49 | 3 |

### I. Cohérence d'exécution

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 51 | Créneau d'exécution par équipe, avec file d'attente et jeton de barrière | 11, 30 | 3 |
| 52 | Registre des autorisations d'exécution : une seule autorisation active par plan, contrôles refaits sous verrou | 13, 51 ; forme finale après 47 | 3 |
| 53 | Traiter `EXECUTION_STARTED`, `PLAN_STALE` (nouveau plan, dans une limite) et les événements finaux | 52 | 3 |
| 54 | Tâche de reprise : issue inconnue, donc `GET_PLAN_STATUS` ; jamais de seconde commande d'exécution | 16, 52 | 4 |

### J. Console, exploitation, livraison

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 55 | Console d'administration (React) : demandes, approbations, équipes, exceptions, exemptions, versions de politiques, constats en observation, audit | 34, puis chaque API au fur et à mesure | 2 à 4 |
| 56 | Métriques, santé et disponibilité (OPA joignable et sur la version active) | 38 | 4 |
| 57 | Tâches de rétention pour les preuves et les tables de messagerie | 39 | 4 |
| 58 | Docker Compose pour le poste local (Kafka avec SASL et ACL, OIDC, OPA, Postgres) | aucune | 0 |
| 59 | CI, charts Helm, workflows de déploiement, guide d'exploitation | 26 | 1 (CI), 4 (Helm) |
| 60 | Tests de bout en bout sur le vrai Orchestrateur et le vrai Processeur, puis tests de charge et sur OpenShift | tout ce qui précède | 5 |

### Migration

| N° | Tâche | Dépend de | Vague |
|---|---|---|---|
| 61 | Faire tourner les règles migrées en mode observation en développement et en préproduction ; comparer leurs constats aux rejets de l'Orchestrateur | 19, 40, 60 | 5 |
| 62 | Passer en mode bloquant les politiques de l'étape 1, puis celles de l'étape 2 | 61 | 5 |
| 63 | Retirer de l'Orchestrateur les règles en double | 62 | 5 |

## 6. Décisions à prendre tôt

Elles ne bloquent pas le démarrage, mais chacune bloque une tâche précise si elle reste ouverte.

| Décision | Bloque |
|---|---|
| Où l'Orchestrateur stocke une équipe enregistrée (le topic `teams` n'a pas d'enregistrement Avro dans ce dépôt) | 16, 44 |
| La recherche d'un plan fonctionne-t-elle entre sous-topologies Kafka Streams, ou faut-il la re-clé de la tâche 18 | 8, 18 |
| Que renvoie le Processeur pour une action au résultat inconnu ou ignorée | 22, 15 |
| Que deviennent les actions dépendantes quand une dépendance échoue (tâche 24) | 14, 15 |

### Décisions prises

| Décision | Réponse | Tâches concernées |
|---|---|---|
| D'où vient l'identifiant d'incarnation d'une ressource | Du fournisseur : c'est l'identifiant attribué par Confluent Cloud. Ni l'Orchestrateur ni la Gouvernance n'en génèrent un | 10, 22, 46 |
