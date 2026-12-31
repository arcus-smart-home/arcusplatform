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

**Removed people's codes** (`PinRemovals`): when a person loses access to the place, their entry in `authorizationByLock` stays `PENDING` on every lock that may hold their code until the lock confirms it is gone: `doorlock:PersonDeauthorized`, `doorlock:AllPinsCleared`, or a `doorlock:PinOperationFailed` with no slot. A no-slot answer doesn't count while a `ClearAllPins` is unconfirmed, and sends the entry to `ERROR` if the lock answered the removal, or a rewrite of the person's code, with "slot state not available" (the driver drops the slot with that status). Requests go out at 0, +5 min, +20 min, +1 h 20, +5 h 20 and +17 h 20; if none is confirmed the entry goes to `ERROR` at about +41 h 20, with a WARN and the `subsystem.doorsnlocks.pinremoval.stuck` metric. A failed clear goes to `ERROR` straight away, because the driver drops a slot whose clear fails. When the lock reconnects or its driver's slot map changes, a removal whose person is still in a slot is asked again, at most every 5 minutes (every 24 hours once in `ERROR`); such a request counts as an attempt, and the next scheduled one is timed from it. While a removed person's code is still being removed, `AuthorizePeople` refuses to authorize them (`doorsnlocks.person.removed`), and deauthorizing them, or a person who is back at the place, asks the removal again, at most every 5 minutes and not once the driver has dropped the slot; the removal keeps its record and its `ERROR`. `SynchAuthorization` clears an `ERROR`.

**One PIN operation at a time per lock.** The drivers confirm PIN writes and clears against a single pending slot per lock, so the subsystem sends a write or clear (an authorization, including a pin-change rewrite and the account owner's automatic one, a deauthorization, or a removal request) only while no other is waiting for an answer on that lock. An operation stops waiting when the lock answers it or when its time runs out: about 2 minutes 5 seconds for an authorization or deauthorization, 2 minutes for a removal request. Answers are matched by person. A `PersonAuthorized` never ends a removal request's wait: it is either an older operation's answer or, on Z-Wave, the removal's own read-back finding the slot still occupied, meaning the clear didn't take. The wait runs out and the retries continue. The app's operations queue behind the one in flight and go one at a time as each is answered or times out; a removal also waits for the app's queued operations. The operation in flight (`pinOpInFlight`, with its timeout) and the queue (`pinOpQueue`) are subsystem variables, so both survive a restart. On start, the operation in flight is shown as pending again and its timeout put back on the clock, or run at once if it has passed. Queued operations for locks still here are shown as pending again and sent in turn; an authorization for someone without a pin here any more is dropped, while a deauthorization stays as long as the driver has them in a slot. Two things are outside this: `ClearAllPins` (`SynchAuthorization`) is not held back, and once an operation's time has run out the next can go while a sleepy lock still has the earlier one queued at the hub. The removal records, the retry time and the unconfirmed `ClearAllPins` locks are kept in the `pinRemovals`, `pinRemovalRetry` and `pinClearAllPending` subsystem variables.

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
