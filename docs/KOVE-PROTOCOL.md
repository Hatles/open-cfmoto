# Spécification Technique du Protocole Kove / ThinkerRide (TFT Screen Mirroring & Control)

Ce document constitue la référence technique exhaustive du protocole de communication, d'appairage, de contrôle et de projection vidéo (Screen Mirroring) utilisé par les tableaux de bord TFT des motos **Kove** (notamment Kove 800X Pro, 800X Rally, 450 Rally, millésimes 2024 à 2026+) équipés du système **ThinkerRide** (identifiants matériels `CQKY_*`), ainsi que son intégration dans **OpenCfMoto** ([`KoveProtocolEngine.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveProtocolEngine.kt), [`KoveBleManager.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveBleManager.kt), [`KovePacketBuilder.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KovePacketBuilder.kt) et [`KoveInputDecoder.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveInputDecoder.kt)).

---

## 1. Architecture Réseau Globale

Le protocole Kove / ThinkerRide repose sur une architecture hybride à **deux phases séquentielles** combinant **Bluetooth Low Energy (BLE)** et **Wi-Fi (TCP)**, avec une inversion des rôles Client/Serveur entre la couche Wi-Fi (802.11) et la couche Transport (TCP).

### 1.1 Topologie et Rôles des Équipements

```
┌──────────────────────────────────────────────────────────────────────────────┐
│                        PHASE 1 : BLUETOOTH LOW ENERGY                        │
│                                                                              │
│  [Téléphone Android]  ────── Connexion GATT (Client) ─────►  [Écran TFT]     │
│     (Client GATT)     ◄──── Notifications JSON (0xFFE2) ───  (Serveur GATT)  │
│                       ───── Commandes JSON (0xFFE1) ──────►                  │
└──────────────────────────────────────────────────────────────────────────────┘
                                       │
              Active le SoftAP Wi-Fi et déclenche le client TCP du TFT
                                       ▼
┌──────────────────────────────────────────────────────────────────────────────┐
│                           PHASE 2 : WI-FI & TCP                              │
│                                                                              │
│  Couche 802.11 (Wi-Fi) :                                                     │
│  [Téléphone Android]  ────── S'associe au SoftAP Wi-Fi ───►  [Écran TFT]     │
│   (Station / Client)                                        (Point d'Accès)  │
│    IP: 192.168.10.2                                         IP: 192.168.10.1 │
│                                                                              │
│  Couche Transport (Sockets TCP) — LE TÉLÉPHONE EST LE SERVEUR :              │
│  [Téléphone Android]  ◄──── Connexion TCP Port 17818 ──────  [Écran TFT]     │
│   (Serveur TCP sur          (Contrôle, Handshake, Keys)      (Client TCP)    │
│    192.168.10.2)      ◄──── Connexion TCP Port 15456 ──────                  │
│                             (Flux Vidéo H.264 + Heartbeat)                   │
│                       ◄──── Connexion TCP Port 15457 ──────                  │
│                             (Heartbeat dédié 200 ms)                         │
└──────────────────────────────────────────────────────────────────────────────┘
```

### 1.2 Adressage IP (SoftAP Wi-Fi)
Une fois le handshake BLE initial effectué, le tableau de bord TFT active son point d'accès Wi-Fi (SoftAP, fonctionnant en 2.4 GHz ou 5 GHz selon le modèle) :
* **IP du tableau de bord TFT (Gateway / TBox)** : `192.168.10.1`
* **IP attribuée au téléphone par DHCP** : `192.168.10.2` (masque `255.255.255.0`)
* **Extraction de l'IP sur Android ([`BikeWifi.kt`](../app/src/main/java/dev/zanderp/opencfmoto/BikeWifi.kt))** :
  * L'adresse IP locale et la passerelle sont lues via `ConnectivityManager.getLinkProperties(network)` (ou `WifiManager.dhcpInfo`).
  * **Attention à l'endianness** : `DhcpInfo` stocke ses entiers en **Little-Endian** sur les architectures ARM. Si l'on passe par `DhcpInfo`, il faut convertir les octets dans l'ordre réseau avant de construire l'`Inet4Address`.

### 1.3 Récapitulatif des Ports Réseau
Aucun port UDP n'est utilisé pour la session de projection. Toute la communication Wi-Fi passe par **3 sockets serveurs TCP** ouverts par le téléphone sur son adresse IP Wi-Fi (`192.168.10.2`) :

| Port | Protocole | Constante ([`KoveProtocolEngine.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveProtocolEngine.kt)) | Rôle du Téléphone | Direction des Données | Description |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`17818`** | TCP | `PORT_CONTROL` | `ServerSocket` | Bidirectionnel | Handshake initial (`TUC GET`, activation binaire, `INSIDENAVI`), écho du heartbeat de sécurité (modèles 2026), réception des touches guidon et télémétrie. |
| **`15456`** | TCP | `PORT_VIDEO` | `ServerSocket` | Téléphone $\rightarrow$ TFT *(+ lecture entrante)* | Envoi de l'en-tête de géométrie (69 octets), du flux vidéo H.264 brut (Annex-B), et d'un heartbeat de 6 octets toutes les 2 s. Lecture continue de l'état du flux entrant du TFT. |
| **`15457`** | TCP | `PORT_HEARTBEAT` | `ServerSocket` | Téléphone $\rightarrow$ TFT | Envoi continu d'un paquet heartbeat binaire de 6 octets toutes les **200 ms** (450 ms dans l'application constructeur) pour détecter immédiatement toute coupure de lien. |

### 1.4 Routage sur le Réseau Wi-Fi de la Moto
Comme le point d'accès Wi-Fi de la moto (`192.168.10.1`) ne fournit **aucun accès à Internet**, le système Android (lorsque les données mobiles 4G/5G sont activées) dépriorise ce réseau Wi-Fi et tente de router le trafic par l'interface cellulaire.

Pour garantir que les connexions du TFT soient acceptées et routées correctement :
1. Le gestionnaire Wi-Fi ([`BikeWifi.kt`](../app/src/main/java/dev/zanderp/opencfmoto/BikeWifi.kt)) acquiert le `Network` correspondant au transport `NetworkCapabilities.TRANSPORT_WIFI`.
2. Chaque `ServerSocket` de [`KoveProtocolEngine`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveProtocolEngine.kt) est ouvert avec `reuseAddress = true`, `soTimeout = 5000` ms (`ACCEPT_TIMEOUT_MS`), et **lié explicitement à l'IP Wi-Fi du téléphone** (`InetSocketAddress(myIp, port)`, soit `192.168.10.2`), et chaque socket accepté est associé au `Network` Wi-Fi (`network.bindSocket(socket)`).

---

## 2. Découverte et Appairage (QR Code, Wi-Fi, Bluetooth)

### 2.1 Convention de Nommage (SSID & Bluetooth)
* Le nom Bluetooth du tableau de bord et le SSID de son point d'accès Wi-Fi sont **strictement identiques**.
* Ils utilisent le préfixe constructeur **`CQKY_`** suivi d'un identifiant alphanumérique propre à l'unité (ex. `CQKY_1a2b3c4d5`, `CQKY_800X_...`), ou plus rarement `KOVE_` / `THINKER*`.
* Dans les chaînes de version interne du firmware, le code matériel associé est `CQKY` (ChongQing KaiYue / Kove).

### 2.2 Format des URLs de QR Code ThinkerRide ([`QrData.kt`](../app/src/main/java/dev/zanderp/opencfmoto/QrData.kt))
Sur l'écran de connexion du tableau de bord TFT, deux types de QR Codes peuvent être affichés :
1. **QR Code d'appairage SoftAP (celui contenant les identifiants Wi-Fi)** :
   Contrairement aux QR codes Carbit/EasyConnect qui utilisent des paires `clé=valeur`, ThinkerRide utilise des **paramètres positionnels** séparés par `&` dans la query string :
   ```text
   http://g.thinkerride.com?<SSID>&<PASSWORD>&ap=1
   ```
   * **Exemple (valeurs fictives)** : `http://g.thinkerride.com?CQKY_1a2b3c4d5&12345678&ap=1`
     * 1er jeton après `?` : **SSID** (`CQKY_1a2b3c4d5`)
     * 2e jeton après `&` : **Mot de passe WPA2-PSK** (`12345678`, typiquement 8 caractères/chiffres)
     * 3e jeton : **`ap=1`** (indique le mode Point d'Accès SoftAP)
   * **Variante jeton brut (sans hôte HTTP)** : `CQKY_1a2b3c4d5&12345678&ap=1`
   * **Variante clé/valeur supportée** : `http://g.thinkerride.com?ssid=CQKY_...&pwd=...&ap=1`
2. **QR Code de téléchargement d'application (à ignorer pour l'appairage)** :
   * Pointe vers `http://g.thinkerride.com/download` ou affiche « Download KOVE APP » sans paramètres SSID/mot de passe.

### 2.3 Découverte et Sélection Bluetooth ([`KoveBleManager.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveBleManager.kt))
Lors du démarrage du moteur de protocole :
1. Si le QR code ou le profil mémorisé fournit une adresse MAC Bluetooth valide, elle est utilisée directement.
2. Sinon, [`KoveBleManager.connectOrAutoSelect`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveBleManager.kt) parcourt la liste des périphériques déjà appairés au niveau du système Android (`BluetoothAdapter.bondedDevices`) :
   * Recherche d'abord une correspondance exacte avec le SSID issu du QR code (car le nom Bluetooth du TFT est identique à son SSID Wi-Fi, ex. `CQKY_1a2b3c4d5`).
   * À défaut, sélectionne le premier appareil dont le nom ou l'adresse contient `CQKY`, `KOVE` ou `THINKER`.
3. Une fois l'adresse MAC obtenue, `connectGatt` est invoqué explicitement sur le transport LE :
   ```kotlin
   bluetoothGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
   ```

---

## 3. Protocole BLE (Bluetooth Low Energy GATT)

La négociation BLE ([`KoveBleManager.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveBleManager.kt)) est **obligatoire** avant que l'écran TFT n'accepte d'ouvrir ses sockets TCP de contrôle et de vidéo. Le téléphone agit comme **Client GATT** et le TFT comme **Serveur GATT**.

### 3.1 Services, Caractéristiques et Descripteurs GATT

| Élément GATT | UUID | Propriétés / Configuration |
| :--- | :--- | :--- |
| **Service Principal** | `0000e0ff-3c17-d293-8e48-14fe2e4da212` | Service GATT primaire ThinkerRide. |
| **Service Alternatif 1** | `0000e0ff-3c17-d293-8e48-14fe2e4da213` | Variante selon modèle / mode de connexion. |
| **Service Alternatif 2** | `0000e0ff-3e17-d293-8e48-14fe2e4da212` | Variante écran flexible / secondaire. |
| **Service Alternatif 3** | `0000e0ff-4017-d293-8e48-14fe2e4da212` | Variante additionnelle supportée. |
| **Write Characteristic** | `0000ffe1-0000-1000-8000-00805f9b34fb` | Téléphone $\rightarrow$ TFT. Type d'écriture : **`WRITE_TYPE_NO_RESPONSE`** (`0x01`). |
| **Notify Characteristic** | `0000ffe2-0000-1000-8000-00805f9b34fb` | TFT $\rightarrow$ Téléphone. Notifications entrantes (JSON en UTF-8). |
| **Descripteur CCCD** | `00002902-0000-1000-8000-00805f9b34fb` | Client Characteristic Configuration. Doit recevoir `ENABLE_NOTIFICATION_VALUE` (`0x01 0x00`). |

#### Algorithme de découverte de service (`onServicesDiscovered`)
La recherche du service suit un fallback à 3 niveaux :
1. Recherche du `SERVICE_UUID` principal (`0000e0ff-3c17-d293-8e48-14fe2e4da212`).
2. En cas d'échec, parcours dans l'ordre des 3 UUIDs alternatifs (`...da213`, `...3e17...da212`, `...4017...da212`).
3. En dernier recours (**scan dynamique**), parcours de tous les `gatt.services` exposés par l'appareil et sélection du premier service contenant à la fois la caractéristique d'écriture `0000ffe1-...` et la caractéristique de notification `0000ffe2-...`.

### 3.2 Séquence Exacte d'Initialisation BLE

```mermaid
sequenceDiagram
    participant Phone as Téléphone (KoveBleManager)
    participant TFT as Écran TFT Kove (GATT Server)

    Phone->>TFT: connectGatt(context, autoConnect=false, TRANSPORT_LE)
    TFT-->>Phone: onConnectionStateChange(GATT_SUCCESS, STATE_CONNECTED)
    Phone->>TFT: gatt.requestMtu(512)
    TFT-->>Phone: onMtuChanged(mtu=512, status=GATT_SUCCESS)
    Phone->>TFT: gatt.discoverServices()
    TFT-->>Phone: onServicesDiscovered(GATT_SUCCESS)
    Phone->>TFT: setCharacteristicNotification(0xFFE2, true)
    Phone->>TFT: writeDescriptor(0x2902, ENABLE_NOTIFICATION_VALUE [01 00])
    TFT-->>Phone: onDescriptorWrite(GATT_SUCCESS)
    
    Note over Phone,TFT: sendInitPackets() (file d'attente cadencée à 150 ms)
    Phone->>TFT: [0xFFE1] {"msg_id":27,"func":"PAIR","act":"get_pairinfo"}
    Phone->>TFT: [0xFFE1] {"msg_id":13}
    Phone->>TFT: [0xFFE1] {"msg_id":25,"msg_type":18,"msg_source":2,"language":2}
    Phone->>TFT: [0xFFE1] {"msg_id":11,"time":"yyyy-MM-dd HH:mm:ss","tag":-1}
    
    Note over Phone,TFT: Démarrage du Heartbeat BLE (toutes les 5000 ms)
    Phone->>TFT: [0xFFE1] {"msg_id":25,"msg_type":24,"msg_source":2,"status":1}

    TFT-->>Phone: [0xFFE2 Notify] {"msg_id":27,"func":"PAIR","act":"send_pairresult","result":1}
    Note over Phone: Active les drapeaux Mirroring & DVR (le TFT se connecte alors aux ports TCP)
    Phone->>TFT: [0xFFE1] {"msg_id":25,"msg_type":23,"msg_source":2,"status":1} (Mirror ON)
    Phone->>TFT: [0xFFE1] {"msg_id":25,"msg_type":21,"msg_source":2,"status":1} (DVR Record ON)
```

#### Détail étape par étape :
1. **Négociation MTU 512 (`onConnectionStateChange`)** :
   Dès que `newState == BluetoothProfile.STATE_CONNECTED`, le téléphone appelle **`gatt.requestMtu(512)`**.
   * *Pourquoi c'est critique* : Sans MTU 512, le MTU BLE par défaut (23 octets, soit 20 octets utiles d'ATT payload) tronque les chaînes JSON envoyées et reçues, en particulier sur les firmwares récents (`SV=2.0.4` sur les modèles 2026).
   * Si `gatt.requestMtu(512)` retourne `false` ou lève une exception, le code appelle immédiatement `gatt.discoverServices()`. Sinon, `gatt.discoverServices()` est appelé dans le callback `onMtuChanged`.
2. **Souscription aux notifications (`setCharacteristicNotification`)** :
   * Appel local de `gatt.setCharacteristicNotification(notifyChar, true)`.
   * Écriture de `BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE` (`byteArrayOf(0x01, 0x00)`) sur le descripteur `00002902-0000-1000-8000-00805f9b34fb` via `gatt.writeDescriptor(descriptor)`.
3. **Envoi des paquets d'initialisation (`onDescriptorWrite` $\rightarrow$ `sendInitPackets()`)** :
   Dès que l'écriture du descripteur réussit (`status == BluetoothGatt.GATT_SUCCESS`), le gestionnaire BLE marque la session comme connectée, appelle `sendInitPackets()` et démarre l'envoi périodique du heartbeat BLE.

### 3.3 Format des Paquets JSON d'Initialisation BLE

Tous les paquets BLE sont des objets JSON sérialisés en UTF-8 **sans caractères de framing ni retour à la ligne**, écrits sur `0xFFE1`.

#### A. Paquets envoyés par `sendInitPackets()` :
1. **Demande d'informations d'appairage (`PAIR`)** :
   ```json
   {"msg_id":27,"func":"PAIR","act":"get_pairinfo"}
   ```
2. **Requête de version (`msg_id: 13`)** :
   ```json
   {"msg_id":13}
   ```
3. **Configuration de la langue du système (`msg_type: 18`)** :
   ```json
   {"msg_id":25,"msg_type":18,"msg_source":2,"language":2}
   ```
   *(Note : `language: 2` configure l'interface en Anglais).*
4. **Synchronisation de l'horloge (`msg_id: 11`)** :
   ```json
   {"msg_id":11,"time":"2026-10-24 10:00:00","tag":-1}
   ```
   *(Format de date : `yyyy-MM-dd HH:mm:ss`).*

#### B. Paquets complémentaires supportés par le firmware ThinkerRide :
* **Requête du code unique TFT (`TUC GET`)** :
  ```json
  {"msg_id":27,"func":"TUC","act":"GET"}
  ```
* **Second paquet de synchronisation d'horloge (`tag: 0`)** :
  ```json
  {"msg_id":11,"time":"2026-10-24 10:00:00","tag":0}
  ```
* **Requête d'informations véhicule (`CAR_INFO`)** :
  ```json
  {"msg_id":27,"func":"CAR_INFO","act":"get_car_info"}
  ```

### 3.4 Notifications Entrantes du TFT (`0xFFE2`) et Validation d'Appairage

Chaque notification reçue dans `onCharacteristicChanged` est décodée en UTF-8.

#### 1. Validation d'appairage (`send_pairresult`) et Activation du Mirroring
Le TFT confirme l'appairage en envoyant sur `0xFFE2` :
```json
{"msg_id":27,"func":"PAIR","act":"send_pairresult","result":1}
```
À la réception de ce message (`msg_id == 27 && act == "send_pairresult" && result == 1`), le téléphone envoie immédiatement les deux commandes d'activation suivantes :
1. **Activation du statut de Screen Mirroring (`msg_type: 23`)** :
   ```json
   {"msg_id":25,"msg_type":23,"msg_source":2,"status":1}
   ```
2. **Activation du statut d'enregistrement DVR (`msg_type: 21`)** :
   ```json
   {"msg_id":25,"msg_type":21,"msg_source":2,"status":1}
   ```
   *(C'est l'envoi de ces flags après `send_pairresult` qui ordonne au TFT d'activer son Wi-Fi et d'initier la connexion cliente TCP vers `192.168.10.2:17818`).*

#### 2. Autres Notifications Envoyées par le TFT sur BLE
* **Rapport de versions (`msg_id: 10, item: 6`)** (en réponse à `{"msg_id":13}`) :
  ```json
  {
    "msg_id": 10,
    "item": 6,
    "version": "UC=202502171551189951_DA=260228_FL=01_SV=2.0.4_TUC=0123456789abcdef_CV=1CQKY60FAC920241501_250414_2.0.1CQKYMTC60FAC920201_260228_01_2.0.4CQKYMTC60FAC920201_250918_01_2.0.38762C92160002_240926_2.1.1",
    "sysversion": "...",
    "mcuversion": "...",
    "btversion": "..."
  }
  ```
  * Structure de la chaîne `version` :
    * `UC` : Identifiant de configuration / build.
    * `DA` : Date du build (`YYMMDD`, ex. `260228` = 28 février 2026).
    * `FL` : Flag matériel (`01`).
    * `SV` : System Version (ex. `2.0.4`).
    * `TUC` : TFT Unique Code (numéro de série hexadécimal sur 16 caractères, ex. `0123456789abcdef`).
    * `CV` : Versions concaténées des sous-composants (UI, MCU `CQKYMTC...`, Bluetooth `8762C...`).
* **Réponse TUC (`func: "TUC", act: "SEND"`)** :
  ```json
  {"msg_id":27,"func":"TUC","act":"SEND","tuc":"0123456789abcdef","tucs":1}
  ```
* **Télémétrie véhicule (`msg_id: 10, item: 3`)** (en réponse à `get_car_info`) :
  ```json
  {"msg_id":10,"item":3,"tire_pressure":0,"remaining_oil":0,"endurance":0}
  ```
* **Capacités matérielles (`msg_id: 10, item: 11`)** :
  Contient les drapeaux de fonctionnalités supportées par le tableau de bord, notamment `"wifi": 2` qui indique la disponibilité du module Wi-Fi.

### 3.5 Heartbeat BLE
Pour maintenir la connexion GATT active et éviter que le TFT ne désactive la session de projection, le téléphone envoie toutes les **5000 ms** (5 secondes) le paquet JSON suivant sur `0xFFE1` :
```json
{"msg_id":25,"msg_type":24,"msg_source":2,"status":1}
```

#### Interrogation périodique de la télémétrie

Le TFT ne pousse la télémétrie qu'une seule fois après l'appairage. Pour la garder à jour, le téléphone la redemande tous les **6 battements** (soit toutes les **30 s**, `TELEMETRY_POLL_EVERY_TICKS`), sur `0xFFE1`, à travers la même file d'envoi :
```json
{"msg_id":10,"item":1}
{"msg_id":10,"item":2}
{"msg_id":10,"item":3}
{"msg_id":27,"func":"CAR_INFO","act":"get_car_info"}
```
* `item 1` : vitesses (`current`, `max`, `average`) ; `item 2` : kilométrage (`total`, `subtotal`) ; `item 3` : pneus, carburant, autonomie.
* Le TFT répond par le message `msg_id: 10` du même `item` (§7.5).
* `{"msg_id":13}` est la demande de **version** (réponse `item: 6`), pas une demande de télémétrie.

### 3.6 Gestion de la File d'Envoi BLE et Reconnexion
La pile BLE d'Android ne supporte pas les appels concurrents ou trop rapprochés à `BluetoothGatt.writeCharacteristic()`. [`KoveBleManager`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveBleManager.kt) implémente donc un mécanisme strict de file d'attente :
* **File FIFO synchronisée** : Les messages sortants sont placés dans une file FIFO protégée par verrou.
* **Cadencement à 150 ms** : Chaque écriture utilise `BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE`, avec un espacement minimal de **150 ms** entre deux écritures BLE consécutives.
* **Réessai automatique en cas d'erreur d'écriture** : Si `gatt.writeCharacteristic(...)` échoue (pile BLE occupée), le paquet est réinséré en tête de file et réessayé au cycle suivant (150 ms plus tard).
* **Backoff exponentiel de reconnexion GATT** : En cas d'erreur de connexion ou de déconnexion GATT inattendue, une reconnexion automatique est planifiée avec un délai doublant à chaque tentative : **1 s, 2 s, 4 s, 8 s, puis 16 s** maximum.

---

## 4. Serveur TCP Contrôle (Port `17818`)

Le téléphone écoute sur le port TCP **`17818`** (`KoveProtocolEngine.PORT_CONTROL`). Dès que le TFT a activé son Wi-Fi et que le téléphone s'y est associé, le TFT se connecte en tant que client TCP à `192.168.10.2:17818`.

Sur ce port cohabitent **deux formats de trames** :
1. **Le framing JSON personnalisé (`0xEE 0xFD ... 0xFF`)** pour les messages JSON.
2. **Le framing binaire `WifiMessageHead` (`[type(1B), subtype/cmd(1B), length_BE(4B), payload]`)** pour les commandes binaires d'activation (`0x01 ...`) et les heartbeats (`0x02 0x01 00 00 00 00`).

### 4.1 Format du Framing Binaire des Paquets JSON (`0xEE 0xFD ... 0xFF`)

Tous les messages JSON envoyés par le téléphone sur le port `17818` ([`KovePacketBuilder.buildJsonControlPacket`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KovePacketBuilder.kt)) sont encapsulés dans la structure suivante :

```
+------------------------+------------------------------+------------------------+-------------------+
| Octets Magiques Début  | Longueur du Payload          | Payload                | Octet Magique Fin |
| 2 octets               | 4 octets (Int32 Big-Endian)  | N octets (UTF-8 JSON)  | 1 octet           |
| 0xEE, 0xFD             | (N >> 24) .. (N & 0xFF)      | {"msg_id":...}         | 0xFF              |
+------------------------+------------------------------+------------------------+-------------------+
  Offset 0..1              Offset 2..5                    Offset 6..(6+N-1)        Offset 6+N
```

* **Octets `0..1` (Header Magic)** : `0xEE 0xFD`
* **Octets `2..5` (Payload Length)** : Entier 32 bits signé en **Big-Endian** représentant uniquement la taille $N$ en octets du payload JSON (sans compter l'en-tête ni le footer).
* **Octets `6..6+N-1` (Payload)** : Chaîne JSON encodée en `UTF-8`.
* **Octet `6+N` (Footer Magic)** : `0xFF`
* **Taille totale de la trame** : $N + 7$ octets.

### 4.2 Séquence Exacte de Handshake sur le Port `17818`

```mermaid
sequenceDiagram
    participant Phone as Téléphone (Port 17818 Server)
    participant TFT as Écran TFT Kove (Client TCP)

    TFT->>Phone: Connexion TCP vers 192.168.10.2:17818
    
    Note over Phone,TFT: Étape 1 : Requête TUC GET immédiate (45 octets)
    Phone->>TFT: EE FD 00 00 00 26 {"msg_id":27,"func":"TUC","act":"GET"} FF
    
    Note over Phone,TFT: Étape 2 : Réponse du TFT (JSON encadré, JSON brut ou Heartbeat 2026)
    TFT->>Phone: TUC SEND / Version UC=... OU Heartbeat (02 01 00 00 00 00)
    opt Si Heartbeat 02 01 00 00 00 00 reçu (Modèles 2026+)
        Phone->>TFT: Écho immédiat : 02 01 00 00 00 00
    end

    Note over Phone,TFT: Étape 3 : Envoi de la séquence d'activation après 100 ms
    Phone->>TFT: [Binaire 6B]   01 01 00 00 00 00 (Ping / Init)
    Phone->>TFT: [Binaire 10B]  01 17 00 00 00 04 00 00 00 02 (Mirror Activation = 2)
    Phone->>TFT: [Binaire 262B] 01 12 00 00 01 00 + "yahoo@yahoo.com" (padded 256B)
    Phone->>TFT: [Binaire 6B]   01 0E 00 00 00 00 (Status Cmd 14)
    Phone->>TFT: [Binaire 6B]   01 11 00 00 00 00 (Status Cmd 17)
    Phone->>TFT: [Framed JSON]  EE FD 00 00 00 27 {"msg_id":27,"func":"INSIDENAVI","query":2} FF
    Phone->>TFT: [Framed JSON]  EE FD 00 00 00 27 {"msg_id":27,"func":"INSIDENAVI","query":1} FF

    Note over Phone,TFT: Le TFT allume l'icône Wi-Fi Mirroring et ouvre les ports 15456 et 15457
```

#### Détail octet par octet des paquets du Handshake :

1. **Étape 1 — Envoi immédiat de `TUC GET` à la connexion** :
   * Payload JSON (38 octets = `0x26`) : `{"msg_id":27,"func":"TUC","act":"GET"}`
   * Trame complète en hexadécimal (45 octets) :
     ```hex
     EE FD 00 00 00 26 7B 22 6D 73 67 5F 69 64 22 3A 32 37 2C 22 66 75 6E 63 22 3A 22 54 55 43 22 2C 22 61 63 74 22 3A 22 47 45 54 22 7D FF
     ```

2. **Étape 2 — Attente du premier message du TFT** :
   Le serveur de contrôle attend le premier paquet valide provenant du TFT (soit la réponse `TUC SEND` / `UC=...`, soit le premier heartbeat `02 01 00 00 00 00`). Dès réception, il déclenche l'envoi unique de la séquence d'activation.

3. **Étape 3 — Pause de `100 ms` puis envoi de la séquence d'activation ([`KovePacketBuilder.buildBinaryHandshakePackets`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KovePacketBuilder.kt))** :
   Après un délai de `100 ms`, le téléphone envoie les **5 paquets binaires bruts** (format `WifiMessageHead` : `[Type=0x01][Cmd][Longueur Int32 BE sur 4 octets][Payload]`), suivis de **2 paquets JSON encadrés** :

   * **Paquet Binaire 1 — Ping / Init Command (6 octets)** :
     * Type : `0x01`, Commande : `0x01` (1), Longueur : `0`
     ```hex
     01 01 00 00 00 00
     ```
   * **Paquet Binaire 2 — Mirror Activation Command (10 octets)** :
     * Type : `0x01`, Commande : `0x17` (23), Longueur : `4` (`0x00000004`), Payload : `0x00000002` (Int32 Big-Endian = `2`)
     ```hex
     01 17 00 00 00 04 00 00 00 02
     ```
   * **Paquet Binaire 3 — Paramètre E-mail Utilisateur / Authentification (262 octets)** :
     * En-tête (6 octets) : Type `0x01`, Commande `0x12` (18), Longueur `256` (`0x00000100`) :
       ```hex
       01 12 00 00 01 00
       ```
     * Corps (256 octets) : Chaîne ASCII/UTF-8 `"yahoo@yahoo.com"` (15 octets) suivie de **241 octets à `0x00`** :
       ```hex
       79 61 68 6F 6F 40 79 61 68 6F 6F 2E 63 6F 6D 00 00 00 ... (241 octets 0x00)
       ```
   * **Paquet Binaire 4 — Status Command 14 (6 octets)** :
     * Type : `0x01`, Commande : `0x0E` (14), Longueur : `0`
     ```hex
     01 0E 00 00 00 00
     ```
   * **Paquet Binaire 5 — Status Command 17 (6 octets)** :
     * Type : `0x01`, Commande : `0x11` (17), Longueur : `0`
     ```hex
     01 11 00 00 00 00
     ```
   * **Paquet JSON Encadré 6 — Navigation Query 2 (46 octets)** :
     * Payload JSON (39 octets = `0x27`) : `{"msg_id":27,"func":"INSIDENAVI","query":2}`
     ```hex
     EE FD 00 00 00 27 7B 22 6D 73 67 5F 69 64 22 3A 32 37 2C 22 66 75 6E 63 22 3A 22 49 4E 53 49 44 45 4E 41 56 49 22 2C 22 71 75 65 72 79 22 3A 32 7D FF
     ```
   * **Paquet JSON Encadré 7 — Navigation Query 1 (46 octets)** :
     * Payload JSON (39 octets = `0x27`) : `{"msg_id":27,"func":"INSIDENAVI","query":1}`
     ```hex
     EE FD 00 00 00 27 7B 22 6D 73 67 5F 69 64 22 3A 32 37 2C 22 66 75 6E 63 22 3A 22 49 4E 53 49 44 45 4E 41 56 49 22 2C 22 71 75 65 72 79 22 3A 31 7D FF
     ```

### 4.3 Heartbeat sur le Port de Contrôle (`17818`) et Décodage du Flux

> [!IMPORTANT]
> **Spécificité critique des modèles Kove 2026+ (ex. firmware `SV=2.0.4`) :**
> Les tableaux de bord Kove 2026 envoient toutes les **1 seconde** un heartbeat binaire de 6 octets (`02 01 00 00 00 00`) sur le **port de contrôle `17818`**. Le téléphone **doit impérativement renvoyer en écho (echo)** ces 6 octets exacts sur le port `17818` dès leur réception. Si cet écho n'est pas renvoyé immédiatement, le TFT considère le handshake de sécurité en échec et **refuse de se connecter au port vidéo `15456`**.

L'analyseur de flux du port `17818` ([`KoveProtocolEngine`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveProtocolEngine.kt)) accumule les octets reçus et applique les 4 règles suivantes par ordre de priorité :

1. **Détection et Écho du Heartbeat Binaire (`02 01 00 00 00 00`)** :
   Si au moins 6 octets sont disponibles et commencent par `0x02, 0x01, 0x00, 0x00, 0x00, 0x00` :
   * Renvoi immédiat de ces 6 octets sur le flux de sortie du port `17818`.
   * Déclenchement du handshake d'activation si ce n'est pas encore fait.
   * Consommation des 6 octets et poursuite de l'analyse.
2. **Détection d'une Trame JSON Encadrée (`EE FD [len 4B BE] [payload] FF`)** :
   Si le flux commence par `0xEE 0xFD` :
   * Si moins de 6 octets sont disponibles, attend la suite de l'en-tête.
   * Lit la longueur `len` en Big-Endian sur les octets `2..5`.
   * **Protection anti-corruption** : Si `len < 0 || len > 65536`, l'en-tête est invalide ; les 2 octets `EE FD` sont ignorés pour resynchroniser le flux.
   * Si moins de `len + 7` octets sont disponibles, attend la réception de la fin de la trame.
   * Extrait la chaîne JSON UTF-8, la transmet à [`KoveInputDecoder`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveInputDecoder.kt), déclenche le handshake si nécessaire, et consomme `len + 7` octets.
3. **Détection d'un JSON Brut non encadré (commençant par `'{'` = `0x7B`)** :
   Certaines versions de firmware envoient des objets JSON sans en-tête `EE FD` :
   * Si l'octet initial est `'{'`, recherche l'accolade fermante équilibrée `}` correspondante.
   * Extrait l'objet JSON complet, le transmet au décodeur d'entrées et consomme les octets correspondants.
4. **Resynchronisation sur Octet Inconnu** :
   Si le premier octet n'est ni `0x02`, ni `0xEE`, ni `'{'` (par exemple une chaîne de version brute `UC=...`), l'analyseur avance jusqu'au prochain marqueur connu (`0x02`, `0xEE` ou `'{'`).

---

## 5. Serveur TCP Vidéo (Port `15456`)

Une fois le handshake du port `17818` validé, le TFT ouvre une connexion cliente TCP vers `192.168.10.2:15456` (`KoveProtocolEngine.PORT_VIDEO`).

### 5.1 En-tête Initial de Géométrie (`VideoSize Header` — 69 octets)

Dès que `ServerSocket.accept()` retourne le socket client sur le port `15456`, et **avant tout envoi de données H.264**, le téléphone envoie un en-tête binaire fixe de **69 octets** ([`KovePacketBuilder.buildVideoSizeHeader`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KovePacketBuilder.kt)) :

```
+---------------------------------------------------+------------------------+-------------------------+
| Nom du Client ("android" + padding 0x00)          | Largeur (Width)        | Hauteur (Height)        |
| 65 octets (Offsets 0..64)                         | 2 octets (UInt16 BE)   | 2 octets (UInt16 BE)    |
| 61 6E 64 72 6F 69 64 00 00 ... 00                 | (W >> 8), (W & 0xFF)   | (H >> 8), (H & 0xFF)    |
+---------------------------------------------------+------------------------+-------------------------+
  Octets 0..64                                        Octets 65..66            Octets 67..68
```

#### Structure octet par octet :
| Plage d'octets | Taille | Type | Valeur / Encodage |
| :--- | :--- | :--- | :--- |
| **`0..6`** | 7 octets | ASCII / UTF-8 | Chaîne `"android"` : `61 6E 64 72 6F 69 64` |
| **`7..64`** | 58 octets | Padding | Rempli de zéros (`0x00`) |
| **`65`** | 1 octet | UInt8 (MSB Width) | `((width shr 8) and 0xFF).toByte()` |
| **`66`** | 1 octet | UInt8 (LSB Width) | `(width and 0xFF).toByte()` |
| **`67`** | 1 octet | UInt8 (MSB Height) | `((height shr 8) and 0xFF).toByte()` |
| **`68`** | 1 octet | UInt8 (LSB Height) | `(height and 0xFF).toByte()` |

* **Exemple concret pour Kove 800X Pro (`600 × 1024`, soit `0x0258` × `0x0400`)** :
  * Octets `0..9` : `61 6E 64 72 6F 69 64 00 00 00`
  * Octets `10..64` : `00` (× 55)
  * Octets `65..68` : `02 58 04 00`

### 5.2 Résolutions et Profils d'Écran Supportés ([`BikeProfile.kt`](../app/src/main/java/dev/zanderp/opencfmoto/BikeProfile.kt))
L'écosystème ThinkerRide / Kove utilise les résolutions natives suivantes :

| Résolution (`W × H`) | Orientation | Hex (`W` / `H`) | Modèle / Forme d'écran |
| :--- | :--- | :--- | :--- |
| **`600 × 1024`** | Portrait | `02 58` / `04 00` | **Kove 800X Pro / Rally** (`Kove800XProfile`, `KoveGeneralProfile`) |
| **`1024 × 600`** | Paysage | `04 00` / `02 58` | **Kove 450 Rally / TaiLin Large Horizontal** (`Kove450RallyProfile`) |
| **`480 × 800`** | Portrait | `01 E0` / `03 20` | **Standard Vertical** (Portrait Small) |
| **`640 × 1284`** | Portrait | `02 80` / `05 04` | **Large Vertical** (Portrait Large) |
| **`1280 × 720`** | Paysage | `05 00` / `02 D0` | **Horizontal Widescreen** (720p Paysage) |
| **`1280 × 640`** | Paysage | `05 00` / `02 80` | **Horizontal Widescreen** (Ultra-large 2:1) |
| **`800 × 800`** | Carré / Rond | `03 20` / `03 20` | **Circular / Round Cluster** (Cadran rond ou carré) |
| **`800 × 640`** | Paysage | `03 20` / `02 80` | **Ping-Pong / Oval** |
| **`800 × 480`** | Paysage | `03 20` / `01 E0` | **TaiLin 480P Horizontal** |

### 5.3 Configuration de l'Encodeur Matériel H.264 et Format du Flux

Le pipeline d'encodage H.264 ([`VideoPipeline.kt`](../app/src/main/java/dev/zanderp/opencfmoto/VideoPipeline.kt) et [`VideoStreamRelay.kt`](../app/src/main/java/dev/zanderp/opencfmoto/video/VideoStreamRelay.kt)) fournit au tableau de bord un flux H.264 conforme aux paramètres suivants :

| Paramètre `MediaFormat` | Clé | Valeur |
| :--- | :--- | :--- |
| **MIME Type** | `KEY_MIME` | `"video/avc"` (H.264) |
| **Profil / Niveau H.264** | `KEY_PROFILE` / `KEY_LEVEL` | `AVCProfileBaseline` / `AVCProfileHigh` (Level 4.0 / 4.1) |
| **Résolution** | `KEY_WIDTH` / `KEY_HEIGHT` | `width` × `height` (`600 × 1024` pour 800X, `1024 × 600` pour 450 Rally) |
| **Bitrate** | `KEY_BIT_RATE` | `1.8 Mbps` à `4 Mbps` (VBR) |
| **Framerate** | `KEY_FRAME_RATE` | `30` fps |
| **Format d'entrée** | `KEY_COLOR_FORMAT` | `COLOR_FormatSurface` (`0x7F000789`) |
| **Intervalle Keyframe (IDR)** | `KEY_I_FRAME_INTERVAL` | `1` seconde |
| **Répétition trame fixe** | `"repeat-previous-frame-after"` | `100_000L` µs (**100 ms** = 10 fps min sur image statique) |

#### Format de transport des NAL Units H.264 sur le Port `15456` :
* **Flux H.264 Annex-B brut (Raw Byte-Stream)** : Les unités d'accès H.264 commençant par les codes de départ Annex-B (`00 00 00 01` ou `00 00 01`, incluant les NAL units SPS `0x67`, PPS `0x68` préfixées sur chaque trame IDR `0x65`, ainsi que les P-frames `0x41`/`0x61`) sont écrites **directement et telles quelles** sur l'`OutputStream` du socket TCP `15456` via [`KoveProtocolEngine.sendVideoFrame`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveProtocolEngine.kt), **sans aucun en-tête de longueur ni framing supplémentaire autour des trames vidéo**.
* **Répétition sur image fixe** : Lorsqu'une carte ou un écran statique est affiché, le maintien d'un flux régulier d'unités H.264 (et du heartbeat sur le port `15456`) empêche le décodeur matériel du TFT de tomber en timeout.

### 5.4 Heartbeat Envoyé sur le Flux Vidéo (Port `15456`)
En parallèle des NAL units H.264, un thread dédié (`Kove-VideoHb`) envoie toutes les **2000 ms** (2 secondes) un paquet heartbeat de **6 octets** directement sur le socket vidéo `15456` :
```hex
02 01 00 00 00 00
```
* **Synchronisation Multi-Thread (`videoStreamLock`)** : L'envoi de l'en-tête de 69 octets, l'écriture des buffers H.264 (`sendVideoFrame`) et l'envoi du heartbeat vidéo partagent tous le même verrou `synchronized(videoStreamLock)`. Le paquet `02 01 00 00 00 00` est donc inséré proprement entre deux unités d'accès H.264 sans jamais s'intercaler au milieu d'une écriture NAL.

### 5.5 Détection de Fermeture du Flux Vidéo par le TFT (`startVideoEofMonitor`)
Dès la connexion du client vidéo sur le port `15456`, un thread de lecture surveille `socket.getInputStream()` :
* Dès que `inputStream.read(buf)` retourne `-1` (EOF) ou lève une `IOException`, le thread passe immédiatement `videoSessionOpen` à `false` et ferme le socket client, ce qui débloque `runVideoSession`, notifie `onDashDisconnected` et planifie la ré-émission des paquets d'initialisation BLE 2 secondes plus tard pour permettre une reconnexion automatique transparente.

---

## 6. Serveur TCP Heartbeat Dédié (Port `15457`)

En plus du heartbeat envoyé toutes les 2 secondes sur le port vidéo `15456` et de l'écho du heartbeat toutes les 1 seconde sur le port de contrôle `17818`, le protocole utilise un **troisième serveur TCP dédié exclusivement au maintien de vie (Keep-Alive)** sur le port **`15457`** (`KoveProtocolEngine.PORT_HEARTBEAT`).

### 6.1 Format Exact du Paquet Heartbeat (`WifiMessageHead`)
Le paquet fait exactement **6 octets** ([`KovePacketBuilder.buildHeartbeatPacket`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KovePacketBuilder.kt)) :
```hex
02 01 00 00 00 00
```
Décomposition selon la structure `WifiMessageHead` :
* **Octet `0`** : `0x02` — `type` (Message de type Heartbeat / Keep-Alive)
* **Octet `1`** : `0x01` — `subtype` (Sous-type 1)
* **Octets `2..5`** : `0x00 0x00 0x00 0x00` — `length` (Entier 32 bits Big-Endian = `0` octet de payload)

### 6.2 Intervalle d'Envoi et Gestion du Socket
* **Intervalle d'émission** : **`200 ms`** (`DEDICATED_HB_INTERVAL_MS`), soit **5 paquets par seconde**, assurant une tolérance maximale aux micro-coupures Wi-Fi et satisfaisant les contraintes de timeout des firmwares 2026+.
* **Remplacement de connexion** : Si le TFT ouvre une nouvelle connexion sur le port `15457` alors qu'une précédente était encore ouverte, l'ancien socket client et son thread associé sont immédiatement fermés et remplacés par la nouvelle session.

---

## 7. Commandes au Guidon / Input et Messages Applicatifs (BLE & TCP `17818`)

### 7.1 Architecture des Boutons Physiques au Guidon
Le commodo gauche de la Kove 800X comporte **Haut / Bas**, **ENT** (menu/validation) et **ESC** (retour). Comportement **vérifié sur une Kove 800X (firmware SV=10.0.1, 2026-11-07)** :

1. **Pendant la projection (mirroring) et dans les menus natifs** : les boutons sont traités **localement** par le TFT (défilement des pages, menus). **Rien n'est transmis** au téléphone, ni en BLE ni sur `17818`. L'app officielle ThinkerRide n'a pas d'autre canal de touches (analyse de ses messages : seuls `MUSIC/control` et `AUDIO/WAKE`).
2. **Sur l'écran MUSIC du TFT** (menu ENT court → `MUSIC`, ou affichage « Music display » via ENT long) : le TFT envoie les boutons **en notification BLE (`0xFFE2`)** sous forme de commandes média.
3. Aucune commande connue ne force l'envoi des touches en projection (`ROAD_NAVI`, `COMBO`, `BT_KEY`, `LED` examinés : `BT_KEY` = clé numérique, `LED keymessage/wirelessbtn` = accessoire séparé).

### 7.2 Commandes Musique depuis l'Écran MUSIC (`MUSIC` / `control`)

À l'ouverture de l'écran MUSIC, le TFT demande l'état de lecture :
```json
{"msg_id":27,"func":"MUSIC","act":"get_status"}
```
Le téléphone répond (BLE `0xFFE1`) avec l'état et, optionnellement, les métadonnées :
```json
{"msg_id":27,"func":"MUSIC","act":"ret_status","status":1}
{"msg_id":27,"func":"MUSIC","act":"ret_msg","title":"…","author":"…","album":"…","lyrics":""}
```

Pressions de boutons sur l'écran MUSIC :
```json
{"msg_id":27,"func":"MUSIC","act":"control","status":2}
```

| `status` | Bouton | Action | Mapping OpenCfMoto (`DashKey`) | KeyCode envoyé à Android Auto |
| :---: | :--- | :--- | :--- | :--- |
| **`0`** | ENT (lecture en cours) | Pause | `DashKey.PAUSE` | `KEYCODE_MEDIA_PAUSE` (127) |
| **`1`** | ENT (en pause) | Lecture | `DashKey.PLAY` | `KEYCODE_MEDIA_PLAY` (126) |
| **`2`** | Haut | Piste précédente | `DashKey.PREV_TRACK` | `KEYCODE_MEDIA_PREVIOUS` (88) |
| **`3`** | Bas | Piste suivante | `DashKey.NEXT_TRACK` | `KEYCODE_MEDIA_NEXT` (87) |

* ESC n'est pas transmis (il quitte l'écran MUSIC).
* ENT alterne 1/0 selon l'état connu du TFT : répondre à `get_status` (et resynchroniser après chaque commande) garde l'icône cohérente.
* Les touches média ne sont annoncées à Android Auto que pour les profils `advertisesMediaKeys = true` (profils Kove).
* La vidéo `:15456` n'est connectée que lorsque le TFT affiche l'écran de projection.

### 7.3 Déclenchement Vocal / Microphone Wake Key
Lorsque l'utilisateur appuie sur le bouton de commande vocale au guidon, le TFT envoie l'un des deux paquets JSON suivants, décodés en `DashKey.ASSISTANT` (`KEYCODE_VOICE_ASSIST`) :
* **Format standard** :
  ```json
  {"msg_id":27,"func":"AUDIO","act":"WAKE"}
  ```
* **Format alternatif (variantes à panneau LED)** :
  ```json
  {"msg_id":27,"func":"LED","act":"start_voice"}
  ```

### 7.4 Autres Messages JSON du Protocole (Téléphone $\rightarrow$ TFT : Appels, Musique, Météo, TPMS, HUD Navigation)

Outre le flux vidéo, le protocole supporte l'envoi d'informations de télémétrie et de guidage du téléphone vers le TFT (via BLE `0xFFE1` ou TCP `17818` encadré par `EE FD ... FF`) :

#### 1. Notification d'Appel Entrant (`msg_id: 3`)
```json
{"msg_id":3,"name":"Jean Dupont","number":"+33612345678"}
```

#### 2. Métadonnées et Statut de Lecture Musicale (`func: "MUSIC"`)
* **Informations sur le titre en cours (`act: "ret_msg"`)** :
  ```json
  {
    "msg_id": 27,
    "func": "MUSIC",
    "act": "ret_msg",
    "title": "Song Title",
    "author": "Artist Name",
    "album": "Album Name",
    "lyrics": "Lyrics line"
  }
  ```
* **État de lecture (`act: "ret_status"`)** :
  ```json
  {"msg_id":27,"func":"MUSIC","act":"ret_status","status":1}
  ```
  *(`status` : `0` = Pause / Arrêté, `1` = En lecture).*

#### 3. Météo et Alertes Météo (`msg_id: 8` & `msg_id: 25`)
* **Mise à jour météo courante** :
  ```json
  {"msg_id":8,"weather":1,"temperature":"22℃"}
  ```
* **Alerte météo** *(attention à l'orthographe protocolaire native `"weather_waring"` sans `'n'`)* :
  ```json
  {"msg_id":25,"msg_type":12,"msg_source":2,"weather_waring":"Heavy Rain Warning"}
  ```

#### 4. Capteurs de Pression des Pneus — TPMS (`func: "TIRE"`)
* **Données d'un capteur (`act: "ret_data"`)** :
  ```json
  {
    "msg_id": 27,
    "func": "TIRE",
    "act": "ret_data",
    "index": 1,
    "unit": 1,
    "pre": 2.4,
    "temp": 28,
    "leak_status": 0,
    "bat_status": 0,
    "temp_status": 0,
    "pre_status": 0
  }
  ```
  * `index` : `1` = Pneu Avant (Front), `2` = Pneu Arrière (Rear).
  * `unit` : `0` = PSI, `1` = Bar.
  * `*_status` : `0` = Normal, `1` = Alerte / Anomalie.
* **Statut d'appairage des capteurs (`act: "tire_match_sta"`)** :
  ```json
  {"msg_id":27,"func":"TIRE","act":"tire_match_sta","front_match_status":1,"rear_match_status":1}
  ```

#### 5. Guidage Navigation HUD Turn-by-Turn (`msg_id: 1` & `func: "NAVI"`)
Permet d'afficher les flèches de manœuvre et les distances directement dans l'interface native du tableau de bord TFT :
* **Format Legacy (`msg_id: 1`)** :
  ```json
  {
    "msg_id": 1,
    "icon": 9,
    "next_road": "D902",
    "cur_retain_distance": 350,
    "path_retain_distance": 12400,
    "remain_time": 920
  }
  ```
* **Format Moderne (`msg_id: 27, func: "NAVI", act: 3`)** :
  ```json
  {
    "msg_id": 27,
    "func": "NAVI",
    "act": 3,
    "icon": 9,
    "next_road": "Route des Grandes Alpes",
    "cur_retain_distance": "350",
    "cur_unittype": 0,
    "path_retain_distance": "12.4",
    "path_cur_unittype": 1,
    "cur_retain_time": 920,
    "remain_time": 1761303600,
    "retain_rate": 75
  }
  ```
  *(`cur_unittype` / `path_cur_unittype` : `0` = mètres, `1` = kilomètres ; `retain_rate` : pourcentage restant `0..100`).*

---

### 7.5 Messages TFT → Téléphone Observés sur une Kove 800X (BLE `0xFFE2`)

| Message | Exemple | Notes |
| :--- | :--- | :--- |
| Télémétrie vitesse | `{"msg_id":10,"item":1,"current":0,"max":0,"average":0}` | envoyé une fois après l'appairage, puis en réponse à l'interrogation périodique (§3.5) |
| Kilométrage | `{"msg_id":10,"item":2,"total":190,"subtotal":198}` | |
| Pneus / carburant / autonomie | `{"msg_id":10,"item":3,"tire_pressure":0,"remaining_oil":0,"endurance":63}` | |
| Clignotants | `{"msg_id":27,"func":"MOTOR_SIGNAL","act":"send_signal","value":3,"status":1}` | `status` 1 = allumé, 0 = éteint ; `value` 2/3/4 (gauche/droite/warning, correspondance exacte à confirmer) |
| Appairage | `{"msg_id":27,"func":"PAIR","act":"send_pairresult","result":1}` | **pas toujours envoyé** : sans lui, envoyer quand même Mirror ON après ~3 s sinon le TFT ferme la vidéo après ~1 min |
| Musique | `{"msg_id":27,"func":"MUSIC","act":"get_status"}` / `control` | uniquement depuis l'écran MUSIC (§7.2) |

Autres `func` connus de l'app officielle (non encore exploités) : `CAR_INFO`, `TIRE`, `ROAD_NAVI`, `INSIDENAVI`, `SCREEN`, `THEME`, `WALLPAPER`, `TTS`, `AUTOOFF`, `ADAS`, `SIM`, `USER`, `COMBO`, `KEY/sendKeyPress` (téléphone → TFT).

## 8. Temporisations et Spécificités par Millésime

### 8.1 Tableau Récapitulatif des Temporisations Protocolaires

| Composant OpenCfMoto | Paramètre | Valeur Exacte | Rôle et Justification Technique |
| :--- | :--- | :--- | :--- |
| [`KoveBleManager.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveBleManager.kt) | Cadencement file d'écriture BLE | **`150 ms`** | Délai minimal entre deux `writeCharacteristic` BLE (`WRITE_TYPE_NO_RESPONSE`) et délai avant réessai si la pile GATT est occupée. |
| [`KoveBleManager.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveBleManager.kt) | Intervalle Heartbeat BLE | **`5000 ms`** | Envoi périodique de `{"msg_id":25,"msg_type":24,"msg_source":2,"status":1}`. |
| [`KoveBleManager.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveBleManager.kt) | Backoff de reconnexion BLE | **`1 s → 16 s`** | Backoff exponentiel (`1000 ms`, `2000 ms`, `4000 ms`, `8000 ms`, `16000 ms`). |
| [`KoveProtocolEngine.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveProtocolEngine.kt) | `ACCEPT_TIMEOUT_MS` | **`5000 ms`** | `soTimeout` appliqué aux 3 `ServerSocket` (`15456`, `17818`, `15457`). |
| [`KoveProtocolEngine.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveProtocolEngine.kt) | Pause pré-handshake `17818` | **`100 ms`** | Délai entre la réception du premier message du TFT sur `17818` et l'envoi de la séquence binaire d'activation. |
| [`KoveProtocolEngine.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveProtocolEngine.kt) | `VIDEO_HB_INTERVAL_MS` (`15456`) | **`2000 ms`** | Intervalle d'envoi du paquet `02 01 00 00 00 00` multiplexé sur le socket vidéo `15456`. |
| [`KoveProtocolEngine.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveProtocolEngine.kt) | `DEDICATED_HB_INTERVAL_MS` (`15457`) | **`200 ms`** | Intervalle d'envoi du paquet `02 01 00 00 00 00` sur le port dédié `15457`. |
| [`KoveProtocolEngine.kt`](../app/src/main/java/dev/zanderp/opencfmoto/protocol/kove/KoveProtocolEngine.kt) | Relance BLE après perte vidéo | **`2000 ms`** | Si le socket vidéo `15456` se ferme pendant que la session est active, `sendInitPackets()` est relancé après 2 s pour déclencher la reconnexion du TFT. |
| [`VideoPipeline.kt`](../app/src/main/java/dev/zanderp/opencfmoto/VideoPipeline.kt) | `"repeat-previous-frame-after"` | **`100 000 µs` (100 ms)** | Force `MediaCodec` à répéter la trame précédente sur image fixe pour maintenir le flux H.264 actif. |

### 8.2 Différences Critiques entre Millésimes 2024 et 2026+
1. **Écho obligatoire du Heartbeat sur le Port `17818` (Modèles 2026+)** :
   * Sur les modèles 2024, l'envoi de `TUC GET` suivi des 5 paquets binaires et des 2 requêtes `INSIDENAVI` suffisait à faire ouvrir le port vidéo `15456` par le TFT.
   * Sur les modèles 2026 (firmware `SV=2.0.4`), le TFT envoie toutes les secondes `02 01 00 00 00 00` sur le port `17818`. Tant que le téléphone ne renvoie pas ces 6 octets en écho sur `17818`, le TFT bloque l'ouverture du port vidéo `15456`.
2. **Négociation BLE MTU 512 (`SV=2.0.4`)** :
   * Les firmwares `SV=2.0.4` échangent des chaînes de version (`UC=...`) dépassant largement 180 octets. L'appel à `gatt.requestMtu(512)` dès `STATE_CONNECTED` avant `discoverServices()` garantit la réception intégrale des notifications JSON sur `0xFFE2`.
3. **Synchronisation de l'activation du Mirroring après `send_pairresult`** :
   * Les commandes d'activation du mirroring (`msg_id: 25, msg_type: 23, status: 1`) et d'enregistrement (`msg_id: 25, msg_type: 21, status: 1`) ne doivent **pas** être envoyées dans le lot initial `sendInitPackets()`, mais **uniquement après** avoir reçu la notification `{"msg_id":27,"func":"PAIR","act":"send_pairresult","result":1}` du TFT.
