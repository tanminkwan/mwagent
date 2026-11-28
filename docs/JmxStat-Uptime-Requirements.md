# get_server_stat (JmxStatFunc) Uptime 확장 요구사항 정의서

> **목적**: JEUS 서버 상태 조회 기능(`get_server_stat` / `JmxStatFunc`)에서 `additional_params`로 대상 서버별 접속 주소(`targets`)가 전달될 경우, 해당 서버의 JVM 가동 시간(`uptime`)을 함께 수집하여 반환하도록 기능 확장
>
> **대상 독자**: MWM Agent 개발팀, mwm-app(중앙 서버) 개발팀
>
> **문서 버전**: 1.0 (2026-11-29) — 초안 작성
>
> **관련 파일**: `src/main/java/mwagent/agentfunction/JmxStatFunc.java`, `tmp/ServerStatus.java`

---

## 1. 개요

### 1.1 배경

현재 `JmxStatFunc`(`functionType = "get_server_stat"`)는 JEUS 관리 서버(DAS, `jmx_target`)에 접속해 `J2EEDomainMBean`을 통해 도메인 내 전체 서버 목록(`getServerListFromDescriptor()`)과 각 서버의 기동 상태(`getServerState(serverName)`)만 조회하여 `[{"server_name": "...", "status": "..."}]` 형태의 JSON 배열로 반환한다.

그러나 운영 환경에서는 서버가 단순히 `RUNNING` 상태인지 여부뿐 아니라, **언제 기동되었는지 / 얼마나 오래 가동 중인지(`uptime`)** 파악해야 재기동 여부 검증 및 장애 진단을 수행할 수 있다. JEUS 구조상 개별 Managed Server의 JVM 통계(`JVMStats`)는 각 서버의 고유 JMX(JNDI) 포트로 직접 접속해야 조회할 수 있으므로(`tmp/ServerStatus.java` 참조), `additional_params`를 통해 서버별 접속 주소 목록(`targets`)을 전달받아 `uptime`을 수집하도록 확장한다.

### 1.2 목표

| 항목 | 내용 |
|------|------|
| **기능명** | `get_server_stat` (`JmxStatFunc` 기능 확장) |
| **실행 방식** | Agent Function (`exe_agent_func` Order → `AgentFuncFactory` → `JmxStatFunc`) |
| **추가 입력** | `additional_params` 내 `{"targets": [{"<server_name>": "<host:port>"}, ...]}` (선택 사항) |
| **제공 기능** | 기존 서버별 `status` 조회 + `targets`에 지정된 `RUNNING` 서버의 JVM `uptime`(ms) 추가 조회 |
| **반환값** | `JSONArray` 내 해당 서버 객체에 `"uptime": <long>` 필드 추가 |
| **핵심 제약** | 1) 하위 호환성 유지 (`additional_params` 미전달 시 기존과 100% 동일 동작)<br>2) JEUS 라이브러리 컴파일 의존성 없이 Reflection으로 `stats.getUpTime().getCount()` 호출 |

### 1.3 범위

**포함 (In Scope)**

- `CommandVO.getAdditionalParamsJson()`(또는 `getAdditionalParams()`)에서 `targets` 배열 파싱 및 `Map<String, String>`(`server_name` → `provider_url`) 매핑 구성
- 도메인 서버 목록 순회 시 `targets`에 매핑되어 있고 `status`가 `"RUNNING"`인 서버에 대해 개별 JNDI/RMBS 연결 수행
- 개별 서버의 JVM MBean(`JEUS:j2eeType=JVM,JMXManager={server},J2EEServer={server},name={server}`)에서 `stats` 속성을 조회하고 `stats.getUpTime().getCount()` 값(ms, `long`) 추출
- 출력 JSONArray의 해당 `server_name` 객체에 `"uptime"` 필드 추가
- 개별 Managed Server JMX 접속/조회 실패 시 전체 명령을 실패 처리하지 않고 해당 서버만 `uptime` 생략(또는 부분 실패 로깅) 후 나머지 서버 계속 처리 및 자원(`JMXConnector`, `InitialContext`) 안전 해제
- JNDI / `ObjectName` 주입 방지를 위한 서버명(`isValidJmxName`) 검증 적용

**제외 (Out of Scope)**

- `HeapSize` 등 `UpTime` 이외의 `JVMStats` 항목 반환 (`ServerStatus.java`에는 예시로 존재하나 본 요구사항에서는 `uptime`만 포함)
- 업타임 값을 날짜 문자열(`yyyy-MM-dd HH:mm:ss`)로 변환하는 로직 (Agent는 원본 `stats.getUpTime().getCount()` 값을 그대로 보내고, 기동 시각 계산 및 포맷팅은 mwm-app에서 처리)
- `RUNNING` 상태가 아닌 서버(예: `SHUTDOWN`, `FAILED` 등)에 대한 개별 JMX 연결 시도

---

## 2. 기능 개요

### 2.1 실행 흐름

```
┌────────────┐                                            ┌──────────────────┐                      ┌──────────────────────┐
│  mwm-app   │                                            │    MWM Agent     │                      │     JEUS Domain      │
└─────┬──────┘                                            └────────┬─────────┘                      └──────────┬───────────┘
      │                                                            │                                           │
      │ 1. 명령 전달 (get_server_stat)                             │                                           │
      │    target_file_path = {"jmx_url":..., "jmx_target":...}    │                                           │
      │    additional_params = {"targets":[{"RAY_MS11":"..."},..]} │                                           │
      │───────────────────────────────────────────────────────────>│                                           │
      │                                                            │ 2. DAS(jmx_target) JNDI/JMX 접속          │
      │                                                            │    - getServerListFromDescriptor()        │
      │                                                            │    - getServerState(serverName)           │
      │                                                            │──────────────────────────────────────────>│
      │                                                            │<──────────────────────────────────────────│
      │                                                            │                                           │
      │                                                            │ 3. 각 서버 순회:                          │
      │                                                            │    status == "RUNNING" 이고               │
      │                                                            │    targets 에 주소가 존재하는 경우        │
      │                                                            │    -> 개별 서버(providerUrl) JMX 접속     │
      │                                                            │    -> JVM MBean "stats" 속성 조회         │
      │                                                            │    -> stats.getUpTime().getCount() 추출   │
      │                                                            │──────────────────────────────────────────>│
      │                                                            │<──────────────────────────────────────────│
      │                                                            │                                           │
      │ 4. 결과 전송 (POST /api/v1/command/result)                 │                                           │
      │    [{"server_name":"RAY_MS11","status":"RUNNING",          │                                           │
      │      "uptime": 86400123}, ...]                             │                                           │
      │<───────────────────────────────────────────────────────────│                                           │
```

### 2.2 클래스 배치

| 구분 | 클래스 / 파일 | 비고 |
|------|--------------|------|
| 수정 | `src/main/java/mwagent/agentfunction/JmxStatFunc.java` | `additional_params`(`targets`) 파싱, 개별 서버 JVM MBean 조회 및 `uptime` 추가 |
| 수정 | `src/test/java/mwagent/agentfunction/JmxStatFuncTest.java` | `targets` 파싱, Reflection 기반 `uptime` 추출, 부분 실패 격리 및 하위 호환성 단위 테스트 추가 |

---

## 3. 인터페이스 정의

### 3.1 요청 (Command)

| 필드 | 값 / 형식 | 필수 | 설명 |
|------|-----------|------|------|
| `target_file_name` | `"get_server_stat"` | Y | Agent Function 식별자 |
| `target_file_path` | JSON String (아래 3.2) | Y | 기존 DAS JMX 접속 파라미터 |
| `additional_params` | JSON String (아래 3.3) | N | 개별 서버 접속 주소 매핑 목록(`targets`). 미지정 시 기존 동작 수행 |

### 3.2 `target_file_path` 스키마 (기존 유지)

```json
{
  "jmx_url": "127.0.0.1:9736",
  "jmx_username": "administrator",
  "jmx_password": "password",
  "jmx_target": "adminServer",
  "jmx_domain": "jeus_domain"
}
```

### 3.3 `additional_params` 스키마 (신규 확장)

```json
{
  "targets": [
    {"RAY_MS11": "127.0.0.1:10110"},
    {"RAY_MS12": "127.0.0.1:10120"}
  ]
}
```

| 필드 | 타입 | 필수 | 설명 |
|------|------|------|------|
| `targets` | Object 배열 (`JSONArray`) | N | 각 원소는 `{"<server_name>": "<provider_url>"}` 형태의 JSON Object |
| `<server_name>` | String (Key) | Y | JEUS 서버명 (예: `"RAY_MS11"`, `"adminServer"`) |
| `<provider_url>` | String (Value) | Y | 해당 서버의 JNDI/JMX 접속 주소 (예: `"127.0.0.1:10110"`, `"server1:9936"`) |

### 3.4 응답 (`ResultVO.result` / `result_text`)

결과는 기존과 동일하게 `JSONArray`를 직렬화한 문자열이다.

#### 예시 1: `additional_params`에 `targets`가 포함된 경우

- `RAY_MS11`: `RUNNING` 상태이며 `targets`에 포함됨 → `"uptime"` 포함
- `RAY_MS12`: `SHUTDOWN` 상태 (`targets`에 포함되어 있으나 미기동) → `"uptime"` 미포함
- `adminServer`: `RUNNING` 상태이나 `targets`에 미포함 → `"uptime"` 미포함

```json
[
  {
    "server_name": "adminServer",
    "status": "RUNNING"
  },
  {
    "server_name": "RAY_MS11",
    "status": "RUNNING",
    "uptime": 14253678
  },
  {
    "server_name": "RAY_MS12",
    "status": "SHUTDOWN"
  }
]
```

#### 예시 2: `additional_params`가 없거나 `targets`가 비어 있는 경우 (기존 하위 호환)

```json
[
  {
    "server_name": "adminServer",
    "status": "RUNNING"
  },
  {
    "server_name": "RAY_MS11",
    "status": "RUNNING"
  }
]
```

---

## 4. 기능 요구사항

### FR-1: `additional_params` (`targets`) 파싱

| ID | 요구사항 |
|----|----------|
| FR-1.1 | `command.getAdditionalParamsJson()`(또는 `command.getAdditionalParams()`)을 확인하여 `null`이거나 빈 문자열이거나 `"targets"` 키가 없으면 빈 맵(`Collections.emptyMap()`)으로 처리하고 기존 `status` 조회만 수행한다. |
| FR-1.2 | `"targets"` 필드가 `JSONArray`인 경우 각 원소(`JSONObject`)를 순회하며 `key`(`server_name`)와 `value`(`provider_url`)를 `Map<String, String>`에 저장한다. |
| FR-1.3 | `targets` 배열 내 원소가 유효하지 않거나(예: `JSONObject`가 아님, `value`가 빈 문자열 또는 `null`), `additional_params` 파싱에 실패하더라도 전체 `get_server_stat` 명령을 중단하지 않고 `WARNING` 로그를 남긴 뒤 유효한 항목만 매핑(또는 기본 `status` 조회)으로 진행한다. |
| FR-1.4 | 동일 `server_name`이 `targets` 배열에 중복 등장할 경우 뒤에 나오는 값으로 덮어쓴다. |

### FR-2: 개별 서버 JMX 연결 및 `uptime` 조회 조건

| ID | 요구사항 |
|----|----------|
| FR-2.1 | DAS(`J2EEDomainMBean`)의 `getServerListFromDescriptor()`로 조회된 각 서버(`serverName`)에 대해 `getServerState(serverName)`로 `status`를 먼저 구한다. |
| FR-2.2 | 다음 조건을 **모두** 만족할 때만 해당 서버의 `uptime` 조회를 수행한다:<br>1) `"RUNNING".equals(state)` (서버 상태가 `RUNNING`임)<br>2) `targets` 맵에 `serverName`에 해당하는 `providerUrl`이 존재하고 비어 있지 않음<br>3) `isValidJmxName(serverName)` 검증을 통과함 (`[A-Za-z0-9_.-]+`) |
| FR-2.3 | `targets`에 존재하더라도 도메인 서버 목록(`getServerListFromDescriptor()`)에 없는 서버명은 출력 `JSONArray`에 임의로 추가하지 않는다 (도메인 서버 목록을 기준으로 순회). |

### FR-3: JVM MBean 조회 및 Reflection 기반 `uptime` 추출

| ID | 요구사항 |
|----|----------|
| FR-3.1 | 개별 서버 접속용 JNDI 환경(`Hashtable<String, String>`) 구성 시 `Context.PROVIDER_URL`에는 해당 서버의 `providerUrl`을 설정하고, `Context.SECURITY_PRINCIPAL` 및 `Context.SECURITY_CREDENTIALS`는 `target_file_path`로 전달받은 `jmx_username`, `jmx_password`를 동일하게 사용한다. |
| FR-3.2 | `Context.INITIAL_CONTEXT_FACTORY`는 기존 `JmxStatFunc`와 동일한 `"jeus.jndi.JNSContextFactory"`를 사용한다. (참고: JEUS에서 `JNSContextFactory`와 `JEUSContextFactory`는 동일 JNDI 컨텍스트 팩토리 계층을 사용하며, 기존 Agent 동작과 일관성을 유지한다.) |
| FR-3.3 | 개별 서버의 `InitialContext`에서 `"mgmt/rmbs/" + serverName`을 lookup 하여 `JMXConnector` 및 `MBeanServerConnection`을 획득한다. |
| FR-3.4 | 대상 JVM MBean의 `ObjectName`은 다음과 같이 생성한다 (`tmp/ServerStatus.java` L134-139 기준):<br>`"JEUS:j2eeType=JVM,JMXManager=" + serverName + ",J2EEServer=" + serverName + ",name=" + serverName` |
| FR-3.5 | `serverMBeanServer.getAttribute(jvmMBeanName, "stats")`를 호출하여 `JVMStats` 객체를 획득한다. |
| FR-3.6 | **Reflection 호출**: Agent 빌드 시점에는 JEUS 전용 JAR(`jeus.management.j2ee.statistics.JVMStats`)가 `lib/`에 존재하지 않으므로 반드시 Reflection으로 호출한다:<br>1) `Object stats = serverMBeanServer.getAttribute(jvmMBeanName, "stats");`<br>2) `Object upTime = stats.getClass().getMethod("getUpTime").invoke(stats);`<br>3) `Object count = upTime.getClass().getMethod("getCount").invoke(upTime);`<br>4) `long uptimeValue = ((Number) count).longValue();` |
| FR-3.7 | 추출된 `uptimeValue`(`long`)를 해당 서버의 `JSONObject`에 `serverObj.put("uptime", uptimeValue)`로 추가한다. |

### FR-4: 예외 격리 및 자원 해제

| ID | 요구사항 |
|----|----------|
| FR-4.1 | 개별 서버의 `uptime` 조회 중 예외(연결 타임아웃, JNDI lookup 실패, MBean 미존재 등)가 발생하더라도 **전체 `JmxStatFunc` 실행은 실패(`isOk=false`)로 처리하지 않는다.** |
| FR-4.2 | 개별 서버 `uptime` 조회 실패 시 `WARNING` 레벨로 서버명, `providerUrl`, 예외 원인을 로그에 남기고, 해당 서버의 `JSONObject`에는 `"server_name"`과 `"status"`만 담아 반환한다(`"uptime"` 키 생략). |
| FR-4.3 | 각 개별 서버의 `JMXConnector`와 `InitialContext`는 반드시 `finally` 블록에서 각각 독립적인 `try-catch`로 `close()`를 호출하여 연결 누수(Connection Leak)가 발생하지 않도록 한다. |
| FR-4.4 | DAS(`adminConnector`, `ctx`)의 `JMXConnector` 및 `InitialContext` 또한 `finally` 블록에서 안전하게 `close()` 되도록 기존 자원 해제 로직을 보완한다. |

---

## 5. 비기능 요구사항

### NFR-1: 보안

| ID | 요구사항 | 우선순위 |
|----|----------|----------|
| NFR-1.1 | JNDI lookup 경로(`"mgmt/rmbs/" + serverName`)와 `ObjectName`에 사용되는 `serverName`은 반드시 `isValidJmxName(serverName)`(`[A-Za-z0-9_.-]+`)을 통과해야 한다. | HIGH |
| NFR-1.2 | `jmx_password`(`Context.SECURITY_CREDENTIALS`)는 어떤 로그 레벨에서도 평문으로 기록되어서는 안 된다. | CRITICAL |

### NFR-2: 호환성 및 빌드

| ID | 요구사항 |
|----|----------|
| NFR-2.1 | **Java 8 호환**: Java 8 문법 및 표준 API만 사용한다 (`--release 8` 및 `temp_jdk` JDK 8 오프라인 빌드 통과 필수). |
| NFR-2.2 | **외부 의존성 무추가**: `pom.xml` 및 `lib/`에 JEUS 관련 JAR나 신규 라이브러리를 추가하지 않는다 (`org.json.simple` 및 표준 `javax.management`, `javax.naming`, Reflection만 사용). |
| NFR-2.3 | **하위 호환성**: `additional_params`를 보내지 않는 기존 `get_server_stat` 명령에 대해 출력 JSON 구조와 동작이 100% 동일해야 한다. |

---

## 6. 처리 규칙 요약

| 상황 | `status` 필드 | `uptime` 필드 | 전체 결과 (`isOk`) |
|------|---------------|---------------|-------------------|
| `additional_params` 없음 / 빈 값 / `targets` 없음 | 포함 (`"RUNNING"` 등) | **미포함** | `true` |
| 서버가 `targets`에 있고 `status == "RUNNING"`, JVMStats 조회 성공 | `"RUNNING"` | **포함 (`long`, ms)** | `true` |
| 서버가 `targets`에 있으나 `status != "RUNNING"` (예: `"SHUTDOWN"`) | `"SHUTDOWN"` | **미포함** (개별 JMX 접속 안 함) | `true` |
| 서버가 `RUNNING`이나 `targets`에 매핑이 없음 | `"RUNNING"` | **미포함** | `true` |
| 서버가 `targets`에 있고 `RUNNING`이나 개별 JMX 접속/MBean 조회 실패 | `"RUNNING"` | **미포함** (`WARNING` 로그 기록) | `true` |
| DAS(`jmx_target`) 자체 접속 실패 또는 `target_file_path` 파싱 실패 | (결과 배열 없음) | (결과 배열 없음) | `false` (기존 에러 메시지 유지) |

---

## 7. 핵심 구현 설계 (코드 구조 예시)

### 7.1 `targets` 파싱 헬퍼 메서드

```java
/**
 * additional_params JSON 문자열에서 {"targets":[{"SERVER1":"host:port"}, ...]} 를 파싱하여
 * serverName -> providerUrl 맵으로 반환한다.
 */
static Map<String, String> parseTargets(String additionalParams)
```

### 7.2 Reflection 기반 `uptime` 추출 헬퍼 메서드

```java
/**
 * stats 객체(jeus.management.j2ee.statistics.JVMStats)에서
 * stats.getUpTime().getCount() 값을 Reflection 으로 추출한다.
 */
static Long extractUptimeCount(Object stats) throws Exception {
    if (stats == null) {
        return null;
    }
    java.lang.reflect.Method getUpTimeMethod = stats.getClass().getMethod("getUpTime");
    Object upTimeStat = getUpTimeMethod.invoke(stats);
    if (upTimeStat == null) {
        return null;
    }
    java.lang.reflect.Method getCountMethod = upTimeStat.getClass().getMethod("getCount");
    Object countObj = getCountMethod.invoke(upTimeStat);
    if (countObj instanceof Number) {
        return ((Number) countObj).longValue();
    }
    return null;
}
```

---

## 8. 테스트 케이스

| ID | 시나리오 | 입력 (`additional_params`) | 기대 결과 |
|----|----------|---------------------------|-----------|
| TC-01 | 정상 `targets` 파싱 (단건/다건) | `{"targets":[{"RAY_MS11":"127.0.0.1:10110"},{"RAY_MS12":"127.0.0.1:10120"}]}` | `Map`에 `"RAY_MS11" -> "127.0.0.1:10110"`, `"RAY_MS12" -> "127.0.0.1:10120"` 정상 매핑 |
| TC-02 | `additional_params`가 `null` 또는 빈 문자열 | `null`, `""`, `"{}"` | 빈 `Map` 반환, 예외 미발생 (하위 호환) |
| TC-03 | `additional_params`가 잘못된 JSON 또는 잘못된 `targets` 타입 | `"{invalid"`, `{"targets":"not-an-array"}` | 빈 `Map` 반환 및 로그 기록, 예외 미전파 |
| TC-04 | Reflection `extractUptimeCount` 정상 추출 | `getUpTime().getCount()`가 `12345678L`을 반환하는 Mock/Stub `stats` 객체 | `12345678L` 반환 |
| TC-05 | `RUNNING` 상태 + `targets` 매핑 존재 시 출력 JSON | `RAY_MS11` (`RUNNING`, `uptime=90000L`) | `{"server_name":"RAY_MS11","status":"RUNNING","uptime":90000}` |
| TC-06 | `SHUTDOWN` 상태 + `targets` 매핑 존재 시 출력 JSON | `RAY_MS12` (`SHUTDOWN`) | 개별 JMX 연결 시도하지 않음, `{"server_name":"RAY_MS12","status":"SHUTDOWN"}` (`uptime` 없음) |
| TC-07 | 개별 서버 JMX 조회 실패 시 격리 | `RAY_MS11` 개별 접속 시 `IOException` 발생 | 전체 명령은 `isOk=true`, `RAY_MS11`은 `status:"RUNNING"`만 포함(`uptime` 생략), 다른 서버는 정상 `uptime` 포함 |
| TC-08 | 유효하지 않은 서버명 방어 | `serverName`에 `../evil` 또는 `a,name=*` 포함 | `isValidJmxName` 실패로 개별 JNDI lookup 차단 |
