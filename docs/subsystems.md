# Subsystem Internals

Subsystems are the platform's feature modules — each one manages a specific domain (security, climate, water, etc.) for a place. They run in the `subsystem-service` container, react to device attribute changes via annotation-driven event handlers, and persist state to Cassandra. All subsystems for a given place share a single-threaded event loop, ensuring consistent, race-free state transitions.

---

## Table of Contents

- [Architecture Overview](#architecture-overview)
- [Framework](#framework)
- [Subsystem Lifecycle](#subsystem-lifecycle)
- [Event Handling](#event-handling)
- [State Persistence](#state-persistence)
- [Device Binding](#device-binding)
- [Subsystem Implementations](#subsystem-implementations)
- [Configuration](#configuration)

---

## Architecture Overview

```
Device attribute change (from hub via Kafka)
        |
        v
ModelStore broadcasts ModelChangedEvent
        |
        v
PlatformSubsystemExecutor.accept()    [single-threaded per place]
        |
        v
For each subsystem in place:
   AnnotatedSubsystem.onEvent()
        |
        v
   Match @OnValueChanged / @OnAdded / @OnRemoved annotations
        |
        v
   Invoke handler method with (Model, Event, SubsystemContext)
        |
        v
   Handler updates subsystem model → context.commit() → Cassandra
```

### Key Classes

| Class | Location | Role |
|-------|----------|------|
| `Subsystem<M>` | `arcus-subsystems` | Interface — `getName()`, `getNamespace()`, `onEvent()` |
| `AnnotatedSubsystem<M>` | `arcus-subsystems` | Annotation-driven event dispatch via reflection |
| `BaseSubsystem<M>` | `arcus-subsystems` | Common lifecycle hooks, attribute helpers, request handlers |
| `SubsystemContext<M>` | `arcus-subsystems` | Messaging, scheduling, variables, persistence API |
| `PlatformSubsystemContext` | `subsystem-service` | Implementation — Cassandra DAO, message bus, correlator |
| `PlatformSubsystemExecutor` | `subsystem-service` | Single-threaded event loop per place, model store listener |
| `SubsystemServiceImpl` | `subsystem-service` | Top-level service — message routing, registry, dispatchers |
| `SubsystemCatalog` | `subsystem-service` | Immutable registry of all subsystem types |
| `CachingSubsystemRegistry` | `subsystem-service` | Guava cache of SubsystemExecutor per place UUID |

### Class Hierarchy

```
Subsystem<M>
  ├─ SecuritySubsystem          (delegates to SecuritySubsystemV1 / V2)
  ├─ SafetySubsystem            (delegates to SafetySubsystemV1 / V2)
  ├─ AlarmSubsystem             (delegates to PlatformAlarmSubsystem / HubAlarmSubsystem)
  └─ AnnotatedSubsystem<M>      (annotation-driven dispatch)
      └─ BaseSubsystem<M>       (lifecycle hooks, attribute helpers)
          ├─ SecuritySubsystemV1, SecuritySubsystemV2
          ├─ SafetySubsystemV1, SafetySubsystemV2
          ├─ PlatformAlarmSubsystem, HubAlarmSubsystem
          ├─ ClimateSubsystem
          ├─ CareSubsystem
          ├─ DoorsNLocksSubsystem
          ├─ PresenceSubsystem
          ├─ WaterSubsystem
          ├─ LightsNSwitchesSubsystem
          ├─ WeatherSubsystem
          ├─ LawnNGardenSubsystem
          ├─ PairingSubsystem
          └─ PlaceMonitorSubsystem
```

---

## Framework

### SubsystemContext

The context is the API subsystems use for all interactions with the outside world:

```java
interface SubsystemContext<M extends Model> extends PlaceContext {
    M model();                                    // Subsystem model (read/write)

    // Messaging
    void broadcast(MessageBody message);
    void send(Address address, MessageBody message);
    void sendResponse(PlatformMessage request, MessageBody message);
    String request(Address address, MessageBody message);   // Fire-and-forget
    void sendAndExpectResponse(Address addr, MessageBody msg,
                               long timeout, TimeUnit unit,
                               ResponseAction<? super M> action);

    // Scheduling
    ScheduledTask wakeUpIn(long time, TimeUnit unit);
    ScheduledTask wakeUpAt(Date timestamp);

    // Variables (JSON-serialized, persisted as _subvars:{name})
    LooselyTypedReference getVariable(String name);
    void setVariable(String name, Object value);

    // Persistence
    boolean isPersisted();
    void commit();              // Save to Cassandra, emit VALUE_CHANGED
    void delete();

    // Subscriptions
    Subscription addBindSubscription(Subscription subscription);
    void unbind();
}
```

**ResponseAction pattern** for async request/response:

```java
interface ResponseAction<M extends Model> {
    void onResponse(SubsystemContext<M> context, PlatformMessage response);
    void onError(SubsystemContext<M> context, Throwable cause);
    void onTimeout(SubsystemContext<M> context);
}
```

A request that gets no response within its timeout ends in `onTimeout`, on the place's event loop. The timeout is a `SubsystemResponseEvent` addressed to the subsystem that sent the request, not to the request's destination (often a hub), and `SubsystemServiceImpl` routes it to the place's executor by that address.

### SubsystemExecutor

Manages all subsystems for a single place. Uses a `SingleThreadDispatcher<AddressableEvent>` to ensure all events for a place are processed sequentially.

**Event routing in `accept()`:**

| Event Type | Action |
|------------|--------|
| `MessageReceivedEvent` (broadcast) | Dispatch to all subsystems, update models, commit all |
| `MessageReceivedEvent` (to service) | Route to service-level handler |
| `MessageReceivedEvent` (to subsystem) | Route to specific subsystem |
| `ScheduledEvent` | Route to target subsystem |
| `SubsystemResponseEvent` | Route to target subsystem |
| `ModelAddedEvent` / `ModelChangedEvent` / `ModelRemovedEvent` | Dispatch to all subsystems (synchronous, keeps model store in sync) |

### Subsystem Service

`SubsystemServiceImpl` is the Kafka listener that feeds messages into executors:

- Listens on broadcast address and all subsystem service addresses
- Two dispatchers: `serviceDispatcher` (ListSubsystems, Reload) and `objectDispatcher` (per-subsystem requests)
- Uses `CachingSubsystemRegistry` to load/cache executors per place
- `SubsystemLoader` implements `PartitionListener` to preload subsystems on partition assignment

---

## Subsystem Lifecycle

```
onAdded()                               First creation for a place
    |                                     Sets defaults: available=false, state=ACTIVE
    v
onStarted()                             After Guice init / service restart
    |                                     Binds to models, syncs current state
    |                                     Calls onUpgraded() if version changed
    v
[Active Operation]                       Handles events, requests, scheduled tasks
    |
    v
onStopped()                             Service shutdown or cache eviction
    |                                     Cleans up subscriptions, stops scheduled tasks
    v
onRemoved()                             Place deleted
                                          Deletes from Cassandra
```

Additional transitions:
- `onActivated()` — Subsystem state changes from `SUSPENDED` to `ACTIVE`
- `onDeactivated()` — Subsystem state changes from `ACTIVE` to `SUSPENDED`

### Base Subsystem Capabilities

`BaseSubsystem` provides built-in request handlers:

| Request | Description |
|---------|-------------|
| `Capability.CMD_GET_ATTRIBUTES` | Return model attributes |
| `Capability.CMD_SET_ATTRIBUTES` | Set attributes with type validation and writability checks |
| `AddTagsRequest` | Add tags to subsystem |
| `RemoveTagsRequest` | Remove tags from subsystem |

---

## Event Handling

### Annotation Types

| Annotation | Fires When | Filter |
|------------|-----------|--------|
| `@Request("method:name")` | Platform request message received | Message type |
| `@OnAdded(query = "...")` | Model added to place | Predicate on model |
| `@OnRemoved(query = "...")` | Model removed from place | Predicate on model |
| `@OnValueChanged(attributes = {...})` | Model attribute changed | Attribute names |
| `@OnReport(query = "...")` | Bulk attribute report received | Predicate on model |
| `@OnMessage` | Any message received | Message type |
| `@OnScheduledEvent` | Scheduled wakeup fires | — |

### Query Predicates

Annotations with `query` parameters use `ExpressionCompiler.compile(query)` to produce `Predicate<Model>` filters. Only matching models trigger the handler.

```java
// Only fires for devices with the 'contact' capability
@OnAdded(query = "base:caps contains 'cont'")
public void onContactAdded(Model m, SubsystemContext<M> ctx) { ... }

// Only fires when device connectivity state changes
@OnValueChanged(attributes = { DeviceConnectionCapability.ATTR_STATE })
public void onConnectivity(Model m, SubsystemContext<M> ctx) { ... }
```

### Dispatch Internals

`AnnotatedSubsystem.onEvent()` routes by event type:

```
AddressableEvent
 ├─ MessageReceivedEvent
 │   ├─ Is request? → handleRequest() → @Request handler lookup
 │   └─ Else → fireMessageReceived() → @OnMessage listeners
 ├─ SubsystemResponseEvent → handleResponse() → ResponseAction callback
 ├─ ModelAddedEvent → fireModelAdded() → @OnAdded listeners
 ├─ ModelChangedEvent → fireModelChanged() → @OnValueChanged listeners
 ├─ ModelReportEvent → fireReport() → @OnReport listeners
 ├─ ModelRemovedEvent → fireModelRemoved() → @OnRemoved listeners
 ├─ ScheduledEvent → fireScheduledEvent() → @OnScheduledEvent listeners
 └─ SubsystemLifecycleEvent → onAdded/onStarted/onStopped/etc.
```

---

## State Persistence

### Cassandra Schema

**Table:** `subsystem` in the `dev` (platform) keyspace

| Column | Type | Description |
|--------|------|-------------|
| `placeId` | uuid | Partition key (place) |
| `namespace` | text | Clustering key (subsystem namespace) |
| `attributes` | map<text, text> | JSON-encoded attribute values |
| `created` | timestamp | Creation time |
| `modified` | timestamp | Last modification |

### Commit Flow

```java
context.commit()
  |
  ├─ Not persisted & not added:
  |    emit base:Added (Capability.EVENT_ADDED) to clients
  |    full upsert to Cassandra
  |
  └─ Persisted & dirty:
       emit VALUE_CHANGED event to clients
       partial update (only changed attributes)
       include failedFromPrevious attributes (resilience retry)
```

### Failure Resilience

`PlatformSubsystemContext` tracks `failedToSave` — a map of attributes that failed to persist in a previous commit. On the next successful commit, these are retried. The in-memory model remains the source of truth.

### Variables

Subsystem variables are JSON-serialized and stored as model attributes with the `_subvars:` prefix:

```java
context.setVariable("alarmState", myState);  // Stored as _subvars:alarmState
context.getVariable("alarmState");            // Returns LooselyTypedReference
```

---

## Device Binding

### AddressesAttributeBinder

Automatically manages a `Set<String>` model attribute that tracks devices matching a query:

```java
private final AddressesAttributeBinder<SecuritySubsystemModel> securityDevices =
    new AddressesAttributeBinder<>(
        "base:caps contains 'seccontact' OR base:caps contains 'secmotion'",
        SecuritySubsystemCapability.ATTR_SECURITYDEVICES
    );

@Override
protected void onStarted(SubsystemContext<SecuritySubsystemModel> context) {
    securityDevices.bind(context);
    // 1. Scans all models for matches, populates initial set
    // 2. Registers ModelAddedListener → auto-adds new matches
    // 3. Registers ModelRemovedListener → auto-removes
    // Returns Subscription for cleanup via context.addBindSubscription()
}
```

Other binder variants:
- `AddressesVariableBinder` — Stores tracked addresses as a variable instead of an attribute
- `MapVariableBinder` — Maps addresses to complex state objects
- `BaseAddressesAttributeBinder` — Abstract base for custom binders

---

## Subsystem Implementations

### Registered Subsystems (13)

Configured in `SubsystemModule.java`:

| # | Subsystem | Namespace | Version | Description |
|---|-----------|-----------|---------|-------------|
| 1 | [Security](#security) | `subsecurity` | 2 | Armed/disarmed security, keypads |
| 2 | [Safety](#safety) | `subsafety` | 2 | Smoke, CO, water leak detection |
| 3 | [Alarm](#alarm) | `subalarm` | 2 | Unified alarm with hub/platform provider switching |
| 4 | [Climate](#climate) | `subclimate` | 1 | Thermostats, temperature, humidity, scheduling |
| 5 | [Care](#care) | `subcare` | 1 | Behavior monitoring, elder care alerts |
| 6 | [Doors & Locks](#doors--locks) | `subdoorsnlocks` | 1 | Locks, motorized doors, pet doors |
| 7 | [Presence](#presence) | `subspres` | 2 | People/device at-home/away tracking |
| 8 | [Water](#water) | `subwater` | 1 | Water heaters, softeners, valves |
| 9 | [Lights & Switches](#lights--switches) | `sublightsnswitches` | 1 | Lights, dimmers, switches |
| 10 | [Weather](#weather) | `subweather` | 1 | NOAA weather radio alerts |
| 11 | [Lawn & Garden](#lawn--garden) | `sublawnngarden` | 1 | Irrigation scheduling, zone control |
| 12 | [Pairing](#pairing) | `subpairing` | 1 | Device pairing workflow state machine |
| 13 | [Place Monitor](#place-monitor) | `subplacemonitor` | 1 | Connectivity, battery, OTA, smart home alerts |

---

### Security

**Namespace:** `subsecurity` | **Version:** 2

Manages armed/disarmed security state with keypad integration.

**Key Attributes:**
- `securityDevices` — All security-capable devices
- `armedDevices` / `bypassedDevices` / `offlineDevices` — Device categorization
- `alarmState` — `DISARMED`, `ARMING`, `ARMED`, `ALERT`, `CLEARING`, `SOAKING`
- `alarmMode` — `OFF`, `ON`, `PARTIAL`
- `keypads` — Keypad device addresses

**Architecture:** Dual V1/V2 implementation. Delegates to `SecuritySubsystemV2` when the alarm subsystem's state (`subs:state`) is `ACTIVE`, `SecuritySubsystemV1` otherwise.

**Key Components:**
- `SecurityStateMachine` — State transitions for security modes
- `KeypadBinder` / `KeypadState` — Keypad device tracking

---

### Safety

**Namespace:** `subsafety` | **Version:** 2

Coordinates smoke, CO, and water leak detection across all safety devices.

**Architecture:** Dual V1/V2 with dynamic delegation (same pattern as Security).

**Key Components:**
- `PreSmokeAddressBinder` — Smoke detector binding
- `SensorStateBinder` — Sensor state management
- `WaterValvesAddressBinder` — Water valve tracking for automatic shutoff

---

### Alarm

**Namespace:** `subalarm` | **Version:** 2

Unified alarm system supporting both platform-side and hub-side alarm processing.

**Alarm Types:** `SMOKE`, `CO`, `SECURITY`, `PANIC`, `WATER`

**Provider Switching:**
- Delegates to `PlatformAlarmSubsystem` or `HubAlarmSubsystem` based on `alarmProvider`
- Switching to HUB: sends `HubAlarmCapability.ActivateRequest`
- Switching to PLATFORM: sends `HubAlarmCapability.SuspendRequest`
- Validates minimum hub firmware version (2.1.0.060) before switching to hub provider
- Only switches in steady state (no active alarms)

**Incident Tracking:** `AlarmIncidentService` manages active alarm incidents and historical records.

---

### Climate

**Namespace:** `subclimate` | **Version:** 1

Manages thermostats, temperature/humidity sensors, space heaters, and fans.

**Devices:** Thermostats, temperature sensors, humidity sensors, space heaters, fans

**Key Feature:** Thermostat scheduling with default presets:

| Time | Heat | Cool |
|------|------|------|
| Morning (6:00) | 21.1C / 70F | 25.6C / 78F |
| Day (8:00) | 18.9C / 66F | 27.8C / 82F |
| Evening (18:00) | 21.1C / 70F | 25.6C / 78F |
| Night (22:00) | 18.9C / 66F | 26.7C / 80F |

Integrates with the Scheduler Service for time-based thermostat commands.

---

### Care

**Namespace:** `subcare` | **Version:** 1

Behavior monitoring for elder care scenarios. Detects activity anomalies and generates alerts.

**Key Components:**
- `BehaviorManager` — Manages behavior templates and monitoring rules
- `BehaviorMonitor` — Tracks behavior violations (e.g., no motion detected for N hours)
- `CallTree` — Notification escalation chain

**Features:**
- Motion/contact/presence-based behavior monitoring
- Alert generation and acknowledgment
- Panic button integration
- IVR notification delivery

---

### Doors & Locks

**Namespace:** `subdoorsnlocks` | **Version:** 1

**Devices:** Door locks, motorized doors, pet doors, contact sensors

**Tracked Sets:**
- `lockDevices` / `jammedLocks` — Lock state and jam detection
- `motorizedDoorDevices` / `obstructedMotorizedDoors` — Motorized door state
- `petDoorDevices` / `unlockedPetDoors` / `autoPetDoors` — Pet door modes

**Key Feature:** Person authorization management — queues lock authorization operations to prevent overloading devices.

---

### Presence

**Namespace:** `subspres` | **Version:** 2

Tracks people and presence devices at home vs. away.

**Tracked Sets:**
- `allDevices` — All presence-capable devices
- `devicesAtHome` / `devicesAway` — Unassigned fobs
- `peopleAtHome` / `peopleAway` — Person-assigned fobs mapped to person addresses
- `occupied` — Boolean: true when any person is present

**Key Predicates:**
- `IS_PRESENCE_DEVICE` — Has PresenceCapability
- `IS_ASSIGNED_DEVICE` — usehint=PERSON (fob assigned to a person)
- `IS_PERSON_AWAY` — Person device with presence != PRESENT

---

### Water

**Namespace:** `subwater` | **Version:** 1

**Tracked Sets:**
- `waterDevices` — All water-related devices
- `closedWaterValves` — Valves currently closed
- `continuousWaterUseDevices` / `excessiveWaterUseDevices` — Ecowater softener alerts
- `primaryWaterHeater` / `primaryWaterSoftener` — Primary device designations

**Events:** `ContinuousWaterUseEvent`, `ExcessiveWaterUseEvent`, `LowSaltEvent`

---

### Lights & Switches

**Namespace:** `sublightsnswitches` | **Version:** 1

**Device Types** (by `devtypehint`): Light, Dimmer, Switch, Halo

**Tracking:**
- `switchDevices` — All light/switch/dimmer devices
- `onDeviceCounts` — `{light: N, dimmer: N, switch: N}` map of currently-on devices

State determined by `swit:state=ON` for switches, `dim:brightness > 0` for dimmers without a switch.

---

### Weather

**Namespace:** `subweather` | **Version:** 1

**Devices:** NOAA weather radios

**Tracked Sets:**
- `weatherRadios` — All weather radio devices
- `alertingRadios` — Map of the current alert's EAS event code to the radios reporting it

**Radio Alert States** (`noaa:alertstate`): `ALERT` (alerting), `HUSHED` (existing alert, hushed), `NO_ALERT` (no alert)

Aggregates alerts by EAS (Emergency Alert System) code. Supports `SnoozeAllAlertsRequest`.

---

### Lawn & Garden

**Namespace:** `sublawnngarden` | **Version:** 1

Manages irrigation controllers with multiple scheduling modes.

**Schedule Modes:** `WEEKLY`, `EVEN` (even days), `ODD` (odd days), `INTERVAL`

**Per-Controller State Machine** (`LawnNGardenStateMachine`) tracks sending the schedule to the controller:
```
INITIAL → UPDATING (changes being sent) → APPLIED;  PAUSED when the controller goes offline mid-update
```

**Requests:** CreateWeeklyEvent, CreateScheduleEvent, UpdateScheduleEvent, RemoveScheduleEvent, ConfigureIntervalSchedule, EnableScheduling, DisableScheduling, StopWatering, Skip (skip next watering)

Tracks `zonesWatering` — map of which zones are currently active per controller.

---

### Pairing

**Namespace:** `subpairing` | **Version:** 1

State machine managing device pairing workflows.

**Key Requests:**
- `StartPairingRequest` — Initiate pairing for a product
- `SearchRequest` — Search for a specific device
- `FactoryResetRequest` — Factory reset a device
- `StopSearchingRequest` — Exit pairing mode
- `DismissAllRequest` — Dismiss pending pairing notifications
- `ListPairingDevicesRequest` — List available devices
- `ListHelpStepsRequest` — Get pairing instructions
- `GetKitInformationRequest` — Kit device information
- `GetS2PinRequest`, `SubmitS2Pin`, `CancelS2Pin` — Z-Wave S2 PIN entry, see [zwave-s2-pin-pairing.md](zwave-s2-pin-pairing.md)

**Protocols:** ZigBee, Z-Wave, WiFi, Bluetooth, IPCD, OAuth

**Pairing duration:** a product's `pairingTimeoutMs`, or `pairing.search.timeoutMs` (5 min), held between 1 s and 15 min by `PairingDuration`, for StartPairing, Search, FactoryReset and the `bridge:StartPairing` a search sends. hub-bridge applies the same bounds to every pairing and unpairing request to a hub, so none keeps a hub's radios open longer. A `bridge:StartPairing` sent straight to a bridge device isn't bounded. The search timer starts from the same value the hub is sent, but a hub that is already pairing keeps its window's timer, so after the steps screens the hub's window can close first (see below).

**Hub leaving pairing mode:** during a hub search, `hub:state` going from `PAIRING` or `UNPAIRING` to `NORMAL` means the hub's window closed or it was stopped. With more than 15 s of the search left, the hub is sent START_PAIRING again for the rest (with the same product pairing mode and `s2PinEntry`), once: the window it keeps from the steps screens, or from an earlier Search, ends before the search's. Otherwise, or if the hub leaves a window the search already renewed, the search ends and the subsystem goes to Idle.

**Hub coming back online:** a hub reports its mode when it connects, and hub-bridge saves it and broadcasts the change, so a hub that comes back still pairing or unpairing shows up as `hub:state` going from `DOWN` to `PAIRING` or `UNPAIRING`. HubRegistry's own change from `DOWN` to `NORMAL` applies only to a hub still at `DOWN`, which happens when a heartbeat shows a hub online after HubRegistry timed it out. That hub isn't asked and may be in a mode it doesn't report again, so after any change from `DOWN` to `NORMAL` its mode is taken as unknown until it reports one.
- **Idle** stops the mode the hub comes back in, since pairing may have ended while it was offline: STOP_PAIRING for `PAIRING`, STOP_UNPAIRING for `UNPAIRING` in the subsystem's own window (see below), and STOP_PAIRING for an unknown mode, with STOP_UNPAIRING too in its own window, but then only within 15 min of pairing ending, as no window the subsystem asks for lasts longer. A StartPairing or Search sent from Idle and still waiting for its answer may be what the hub is pairing for, so its answer decides: it moves on to the steps or the search, and a refusal or an expiry stops the hub, along with what the request asked for, since one that got no answer may still reach it.
- **A hub search** needs nothing for a hub back at `PAIRING`: the platform's view of it is right again, the end of its window shows up as a change to `NORMAL`, and a search that ends first goes to Idle, which stops it. A hub back at `NORMAL` in an unknown mode, or in the subsystem's own unpairing, is sent STOP_PAIRING (STOP_UNPAIRING when unpairing) then START_PAIRING for the rest of the search, or with 15 s or less left the search ends and Idle stops it.
- **The steps screens** are left to their own timers. A StartPairing or Search sends STOP_PAIRING first while the mode is unknown, and STOP_UNPAIRING first to an unpairing hub. The reset steps leave an unpairing hub alone and stop it on their way out, if the window is the reset's.
- Going to Idle also stops a pairing or unpairing change still on its way to the hub.

**Unpairing the subsystem owns:** the pairing subsystem isn't the only thing that unpairs the hub. Removing a device (`dev:Remove`) sends it `hub:UnpairingRequest` START_UNPAIRING, and so can a client such as Oculus. So the subsystem records when the hub's unpairing window is its own (the `hubUnpairingOwned` variable, saved with the others so that it survives a restart), and stops or acts on an unpairing hub only then. Any other unpairing, including one it never saw start, is left to the hub's own timer, which hub-bridge holds to 15 min: Idle doesn't stop a hub that comes back online in it, nor do going to Idle, the end of the reset steps, or an unknown mode after HubRegistry's heartbeat path, and a search leaves it to end, which shows up as a change to `NORMAL`. Only a client's StartPairing or Search stops it, as the hub can't pair while unpairing.
- The window is the subsystem's once its FactoryReset sends START_UNPAIRING to a hub that isn't unpairing. A hub already unpairing keeps that window for the reset, so it becomes the reset's only when the hub accepts. A mock FactoryReset sends nothing and owns nothing.
- It stops being the subsystem's when the hub leaves unpairing while online (`UNPAIRING` to `NORMAL`; a FactoryReset stops a pairing hub first, so `PAIRING` to `NORMAL` doesn't count) or reports `PAIRING`, when the subsystem sends STOP_UNPAIRING, and when Idle sees the hub back at `NORMAL` more than 15 min after pairing ended.
- A FactoryReset that is refused or expires gives up the window if the hub is at `NORMAL` or `PAIRING`, as it never entered unpairing for it or has left. If the hub is unpairing or offline, the window is left as it was: a hub that entered unpairing for the reset, its answer lost, is stopped when the search ends or by Idle, and one that was already in someone else's window stays theirs.
- A FactoryReset still on its way when pairing ends is stopped only if the hub isn't unpairing: one that is kept its window for it, and is stopped only if that window is the subsystem's.

Pairing is different: Idle stops any pairing a hub comes back in, since every device that joins is added without anyone being asked, and nothing in the platform or Oculus asks a hub to pair other than this subsystem.

During a search, neither is acted on while a request to the hub is waiting for its answer, which decides instead, or while a device waits for an S2 PIN; the end of the wait looks again, and so does a successful answer if the hub came back online while it waited. A pairing or unpairing change asked of the hub (`pendingPairingState`) counts for twice `pairing.request.timeoutMs`, so a lost answer can't be taken for something the hub does later. When it expires unanswered it is treated as a failed request: a hub at `NORMAL` or in the subsystem's own unpairing then ends the search, and going to Idle stops what the request asked for too. A hub in someone else's unpairing is left to it, and a failed pairing request is stopped straight away, as it may still reach the hub after the search has ended (an unpairing hub drops the STOP). A hub's error reply to START_PAIRING or START_UNPAIRING is also a failure. Only the latest request's answer counts, not one a newer request replaced or one let go of when pairing ended: an older request's failure doesn't end the newer one, and its success doesn't take the newer one's place, nor does a late FactoryReset success show `HUB_UNPAIRING` in Idle. After a failure the search doesn't send START_PAIRING again, when the hub leaves its window or when an S2 PIN wait ends, unless the hub comes back online at `NORMAL` or in the subsystem's own unpairing, or the client searches again. A mock search never asks the hub to pair, whatever the hub reports.

**Kit Support:** Maps ZigBee EUI-64 IDs to protocol addresses via `ManufactureKittingDao`.

---

### Place Monitor

**Namespace:** `subplacemonitor` | **Version:** 1

Hub and device health monitoring with smart home alerts. Uses a pluggable handler architecture.

**Handler Plugins:**

| Handler | Responsibility |
|---------|---------------|
| `OfflineNotificationsHandler` | Device/hub offline notifications |
| `FullBatteryNotificationsHandler`, `LowBatteryNotificationsHandler`, `VeryLowBatteryNotificationsHandler`, `CriticalBatteryNotificationsHandler`, `DeadBatteryNotificationsHandler` | Battery level notifications |
| `DeviceOTAHandler` | Firmware update tracking |
| `DefaultRuleHandler` | Auto-create default rules for newly paired devices |
| `PlacePairingModeHandler` | Hub pairing state monitoring |
| `BridgeDeviceAddHandler` | Bridge device addition |
| `SmartHomeAlertHandler` | Platform-level smart home alerts |

**Events:** `HubOffline` / `HubOnline`, `DeviceOffline` / `DeviceOnline`

**Smart Home Alert Types** (`SmartHomeAlert.alerttype`):
- `place_hub_offline`
- `dev_err_offline`, `dev_err_offline_battery`
- `dev_warn_battery_low`
- `dev_err_garagedoor_obstruction`, `dev_warn_lock_jam`

---

## Configuration

### SubsystemConfig Properties

```properties
subsystems.threads.max = 20               # Main thread pool size
subsystems.threads.keepAliveMs = 100       # Thread keep-alive
subsystems.scheduler.threads = 5           # Scheduler pool size
subsystems.queue.depth = 100               # Per-subsystem event queue

subsystem.place.cache.concurrency.level = 64
subsystem.place.cache.expire.access.ms = -1
subsystem.place.cache.initial.capacity = -1
subsystem.place.cache.max.size = -1
subsystem.place.cache.soft.values = false
subsystem.place.preload = true             # Preload subsystems on partition assignment
```

### Model Types Tracked per Place

The subsystem executor subscribes to model changes for: `Account`, `Device`, `Hub`, `PairingDevice`, `Person`, `Place`, `Scheduler`, `Subsystem`.
