# RRO 아키텍처 및 다중 플랫폼 SystemProperty 설계 노트

> 이 문서는 `rro-gradle-plugin`을 실제 AAOS(Android Automotive OS) 시스템 앱에 적용할 때의 아키텍처 기준과, 아직 확정되지 않은 다중 플랫폼 프로퍼티(예: `ro.sdv.*` / `ro.legacy.*`) 대응안을 정리한 설계 메모입니다.

---

## 1. RRO-First 아키텍처 역할 경계

앱 코드와 RRO가 한 저장소에 있고, `SystemProperty` 정의는 외부 플랫폼/BSP 저장소에서 관리되는 환경에서는 **회귀(Regression) 격리**와 **이중 판단(Split Brain) 방지**가 핵심입니다.

### 1.1 책임 분리 (SSOT)

| 구분 | 담당 수단 | 예시 |
| :--- | :--- | :--- |
| **런타임 동적 상태 · ECU/하드웨어 사양** | `VehicleProperty` (VHAL) | 현재 거리 단위 값, 시트 열선 상태, 실시간 배터리·도어 상태, VHAL `configArray` |
| **출시 후 고정 SKU 조건 (리소스 + 기능 플래그/옵션 배열)** | **RRO 단일 창구 (`RroR`)** | 국가별 지원 단위 목록, 법규 동의 체크박스 노출 여부, 차량 이미지, 다국어 문구, 브랜드 테마 |
| **앱 코드 (`ViewModel` / `UseCase` / `UI`)** | 도메인 계약만 참조 (`SystemProperties` 직접 참조 0줄) | `FeaturePolicy`, `RroR.string.*`, `RroR.drawable.*` |

> 유일한 예외: VIN, 시리얼 번호, 동적 URL처럼 열거형으로 표현 불가능한 임의 문자열 프로퍼티만 별도 `DeviceInfoProvider` 등에서 직접 조회합니다.

### 1.2 이 구조의 장점
1. **앱 코드 동결(Freeze) & 회귀 격리**: 특정 국가·트림 스펙 변경 시 앱 APK(`classes.dex`)는 수정하지 않고 해당 조건의 RRO APK만 추가·수정하므로 타 지역 회귀 가능성이 구조적으로 차단됩니다.
2. **외부 프로퍼티명 변경 충격 흡수**: 외부 레포에서 프로퍼티명(`persist.vendor.car.region` → `ro.vendor.eol.region`)이나 값 문자열이 바뀌어도 앱 코드는 수정할 필요 없이 RRO `build.gradle.kts` 1줄만 변경하면 됩니다.
3. **이중 판단(Split Brain) 차단**: 코드와 RRO가 같은 `SystemProperty`를 각자 판단해 엇박자가 나는 문제를 원천적으로 제거합니다.
4. **전 조합 정적 검증 및 가시성**: `verifyRroOverlays`(충돌·중복·오타·포맷 지정자)와 `generateRroMatrixReport`(`rro-matrix.md`)로 모든 SKU 조합의 최종 동작을 한 곳에서 검증할 수 있습니다.

### 1.3 앱 내부 연동 패턴 (`RroR` + `FeaturePolicy`)
- **전용 `base` 모듈 (`RroR`)**:
  - RRO 오버라이드 대상 리소스를 전용 `base` 모듈에 모아두고 `import com.example.rro.base.R as RroR` 별칭(및 `rro_` 접두사)을 사용하면, 별도의 `@RroRes` 커스텀 어노테이션 없이도 코드 전체에서 RRO 대상 리소스가 즉시 구분됩니다.
  - 순수 UI 리소스(`string`, `drawable`, `color`, `dimen`)는 UI 레이어에서 `RroR`을 직접 참조합니다.
- **얇은 읽기 전용 어댑터 (`FeaturePolicy` / `RroFeaturePolicy`)**:
  - 로직·UI 분기에 관여하는 RRO 값(`bool`, `integer`, `string-array` → 도메인 Enum)만 `FeaturePolicy` 인터페이스로 래핑해 `ViewModel`/`UseCase`에 주입합니다.
  - **핵심 원칙**: `RroFeaturePolicy` 구현체 안에는 `if`/`when` 조건 로직이나 `SystemProperties` 직접 조회를 금지하고, 오직 `context.resources.get*(RroR.*)` 1:1 위임(및 단순 Enum 변환)만 허용합니다.
  - 테스트에서는 `FakeFeaturePolicy`를 주입해 Robolectric 없이 순수 JVM 단위 테스트로 모든 SKU 분기를 검증할 수 있습니다.

---

## 2. [미확정 가정] 동일 시스템 이미지에서 복수 플랫폼 SystemProperty 키 지원

### 2.1 배경 및 제약
- 같은 역할을 하는 시스템 프로퍼티 키가 차종 플랫폼에 따라 다를 수 있음 (예: SDV 차종 `ro.sdv.region`, Legacy 차종 `ro.legacy.region`).
- **전제 조건**:
  - **동일한 시스템 이미지**가 SDV와 Legacy 차종을 모두 지원해야 함.
  - OS 부팅 스크립트(`init.rc`)는 수정 불가 (부팅 시 단일 공통 프로퍼티로 정규화할 수 없음).
- **Android `<overlay>` 스펙 제약**:
  - `android:requiredSystemPropertyName="ro.sdv.region,ro.legacy.region"`은 **AND 조건**이며 **OR 조건을 지원하지 않음**.
  - 따라서 RRO APK 1개가 두 키를 동시에 매칭할 수 없고, 동일 이미지 안에 SDV용 RRO APK 세트와 Legacy용 RRO APK 세트를 **함께 탑재**해야 함.

### 2.2 Android OS 필수 확인 사항
1. **고유 `applicationId` 및 파일명**: 두 세트가 같은 시스템 이미지에 공존하려면 패키지명과 APK 파일명이 달라야 함 (예: `...rro.sdv.region_usa` vs `...rro.legacy.region_usa`).
2. **프로퍼티 배타성**: SDV 차종에는 `ro.sdv.*`만, Legacy 차종에는 `ro.legacy.*`만 설정되는지 확인 필요. 만약 과도기 차종에서 둘 다 동시에 설정될 가능성이 있다면 `OverlayConfig`(`config.xml`) 순서로 우선순위(예: SDV 우선)를 명시해야 함.

---

### 2.3 후보 해결안 비교

#### 방안 A: 초경량 모듈 2개가 단일 `overlays/` 공유 *(현재 플러그인 그대로 즉시 적용 가능)*

리소스 파일(`overlays/`)과 `base` 모듈은 **단 1세트만 유지**하고, 프로퍼티 바인딩만 다른 얇은 Gradle 모듈 2개를 둡니다.

```text
rro-settings/
├── base/                      # 공통 Layer 0 기본 리소스 (1개)
├── overlays/                  # 공통 오버레이 리소스 (1세트, 중복 0)
│   ├── region_overseas/res/
│   ├── region_usa/res/
│   └── fuel_ev/res/
├── sdv/build.gradle.kts       # overlayPackagePrefix = "...rro.sdv", "ro.sdv.*"
└── legacy/build.gradle.kts    # overlayPackagePrefix = "...rro.legacy", "ro.legacy.*"
```

- **장점**:
  - 플러그인 코드 변경 및 복잡도 증가 0.
  - SDV와 Legacy 간 **프로퍼티 키뿐 아니라 값 문자열까지 달라도** (예: `"USA"` vs `"US"` / `"01"`), 각 모듈의 `RroPropertyValue` enum 매핑만 다르게 주고 동일한 `overlays/` 폴더를 100% 재사용 가능.
  - 플랫폼별 프로퍼티 구성이 일부 다르더라도(예: SDV 전용 신규 프로퍼티 존재) 유연하게 분리 가능.
  - Android 11+ `OverlayConfig`는 `<merge path="..."/>` 지시자를 공식 지원하므로 2개의 `config.xml`을 손쉽게 병합 가능.
- **단점**:
  - 모듈이 2개로 나뉘고 APK 산출 디렉터리 및 `config.xml`도 2곳으로 분리됨.
  - 공통 그룹 정의를 두 `build.gradle.kts`에 공유하려면 별도 convention plugin/헬퍼로 추출 필요.

#### 방안 B: 플러그인에 Property Profile (`sdv` / `legacy`) 기능 추가 *(단일 모듈 유지)*

단일 RRO 모듈에서 여러 플랫폼 프로파일을 선언해, 한 번의 빌드로 두 세트의 APK와 통합 `config.xml`을 생성하도록 플러그인을 확장하는 방안입니다.

```kotlin
// 구상 스케치 (미구현 — 요구사항 확정 후 설계)
rroOverlays {
    targetPackage = "com.example.settings"
    apkNamePrefix = "SettingsRro"
    baseResDirs(file("base/src/main/res"))

    // 예: 동일 오버레이 스키마에 대해 플랫폼 프로파일별 프로퍼티 키 매핑
    // profile("sdv") { ... }
    // profile("legacy") { ... }
}
```

- **장점**:
  - 단일 모듈에서 SDV + Legacy APK를 한 폴더(`build/outputs/rro/release/`)로 수집하고, 통합 `config.xml` 1개를 자동 생성.
  - `overlays/` 스키마·그룹 정의와 `verifyRroOverlays` 검증이 1회로 일원화됨.
- **단점**:
  - 플러그인 DSL과 AGP flavor 구조(추가 `flavorDimension` 또는 프로파일×타겟 확장)가 복잡해짐.
  - 프로퍼티 키만 다른 경우엔 단순하지만, 프로파일마다 **허용 값 문자열이나 프로퍼티 목록 자체가 다르면** DSL 복잡도가 급증함.

---

### 2.4 추후 방향 확정을 위한 확인 체크리스트

실제 요구사항이 확정되면 아래 4가지를 확인한 뒤 방안 A 또는 방안 B를 선택합니다.

- [ ] SDV와 Legacy에서 다른 것이 **프로퍼티 키 이름만**인가 (`ro.sdv.region` vs `ro.legacy.region`), **값 문자열**까지 다른가 (`"USA"` vs `"01"`)?
- [ ] 모든 프로퍼티가 플랫폼별로 다른가, 아니면 일부 프로퍼티만 다른가?
- [ ] 한 차량에 SDV·Legacy 프로퍼티가 동시에 세팅되는 과도기 케이스가 존재하는가? (존재한다면 우선순위 규칙 필요)
- [ ] 시스템 이미지 패키징 파이프라인에서 **단일 통합 `config.xml`**이 필수인가, 아니면 `OverlayConfig` `<merge path="..."/>`로 다중 파일을 수용할 수 있는가?

---

## 3. [미확정 가정] 차종 시리즈별 RRO 배포 방식 이원화 (다중 조건부 vs 단일 무조건)

### 3.1 배경
차종 시리즈에 따라 시스템 이미지 구성 방식이 다를 수 있음:
- **시리즈 A (통합 이미지)**: 모든 조건부 RRO APK를 이미지에 함께 탑재하고, 부팅 시 `requiredSystemProperty*`로 OS가 자동 분기.
- **시리즈 B (전용 이미지)**: 이미지 빌드 시점에 이미 차종·지역이 확정되어 있어, `requiredSystemProperty`가 없는 **단일 무조건(Unconditional) RRO APK 1개**만 탑재 (시스템 프로퍼티 자체가 존재하지 않을 수도 있음).

### 3.2 RRO-First가 결정적으로 유리한 이유 (배포 메커니즘 추상화)

```text
[시리즈 A: 통합 이미지]  동일한 App APK  ◀──  다중 조건부 RRO APK 세트 (requiredSystemProperty로 부팅 시 선택)
[시리즈 B: 전용 이미지]  동일한 App APK  ◀──  단일 무조건 RRO APK 1개   (이미지 빌드 시 확정, property 불필요)
```

- 앱 코드가 `SystemProperties`를 직접 참조하면, 프로퍼티가 없는 시리즈 B에서 예외 분기가 필요해져 **단일 앱 바이너리 유지가 깨짐**.
- **RRO-First (`RroR` + `RroFeaturePolicy`)**에서는 앱이 *"리소스가 부팅 시 프로퍼티로 선택됐는지(시리즈 A), 이미지 빌드 시 단일 APK로 고정됐는지(시리즈 B)"*를 알 필요가 없어, **완전히 동일한 앱 APK 1개**로 두 시리즈를 모두 지원할 수 있음.

### 3.3 단일 `overlays/` 소스에서 시리즈 B 산출 (`packageFlattenedRro<BuildType>`)
- 시리즈 B용 단일 무조건 RRO APK는 본질적으로 `overlays/`의 계층형 오버레이들(예: `region_overseas` → `region_usa` → `fuel_ev` → `region_usa__fuel_ev`)을 특정 기기의 시스템 프로퍼티 스냅샷 기준으로 priority 순으로 미리 병합(flatten)하고 `requiredSystemProperty*`를 제거해 패키징한 APK 1개와 동일함.
- 플러그인의 `packageFlattenedRro<BuildType> -Prro.propertiesFile=properties.txt` 태스크로 지원됨 (`adb shell getprop > properties.txt` 출력 `[key]: [value]`와 일반 `key=value` `.prop` 포맷 모두 지원).
- 이를 통해 **리소스 원본(`overlays/`)을 중복 관리하지 않고**, 동일 소스에서 시리즈 A(다중 조건부 APK 세트)와 시리즈 B(단일 정적 무조건 APK)를 모두 산출할 수 있음.

