# PHƯƠNG PHÁP TEST ĐƠN VỊ ANDROID JAVA (TỪ CÁC DỰ ÁN TRONG WORKSPACE)

Nguồn tài liệu: Tổng hợp từ `chatbot`, `shizuku-manager`, `Nexora`, `MusicPlayer` trong workspace.

---

## 1. TỔNG QUAN

Mọi dự án đều dùng **JUnit 4** kết hợp **Robolectric** để viết test đơn vị trên JVM, không cần thiết bị Android thật.

Hai loại test phổ biến:

| Loại | Runner / Annotation | Dùng khi nào |
|------|---------------------|--------------|
| **Unit Test thuần** | `@Test` (JUnit 4) | Logic puro: tính toán, validate, parse, formatter, model |
| **Robolectric Test** | `@RunWith(RobolectricTestRunner.class)` + `@Config(sdk = X)` | Cần `Context`, `Resources`, `Activity`, `Navigation`, `Theme` |

---

## 2. CẤU TRÚC THƯ MỤC CHUẨN

```
app/src/test/java/<package>/
├── ExampleUnitTest.java          # Test logic thuần
└── ExampleRobolectricTest.java   # Test cần Android Context
```

Package của test **trùng với package của source code** để dễ truy cập các class internal/package-private nếu cần.

---

## 3. DEPENDENCY CHUẨN (trong `app/build.gradle.kts`)

```kotlin
dependencies {
    // Unit test thuần
    testImplementation("junit:junit:4.13.2")
    
    // Robolectric (test cần Android Context)
    testImplementation("org.robolectric:robolectric:4.11")
    
    // AndroidX test core (dùng ApplicationProvider)
    testImplementation("androidx.test.ext:junit:1.1.5")
    
    // Nếu dùng Room / LiveData trong test
    testImplementation("androidx.arch.core:core-testing:2.2.0")
}
```

---

## 4. CÁCH VIẾT TEST (THEO PHÒNG CÁCH CÁC DỰ ÁN THỰC TẾ)

### 4.1. Unit Test thuần — test model và logic

**Ví dụ từ `shizuku-manager`:**

```java
@Test
public void appState_distinguishesDisabledAndSuspended() {
    AppInfoModel enabledApp = new AppInfoModel("com.a", "A", "1.0", 1, 1000, "/a.apk", 1, 1, false, true, 0, false, false);
    AppInfoModel disabledApp = new AppInfoModel("com.b", "B", "1.0", 1, 1001, "/b.apk", 1, 1, false, false, 3, false, false);

    assertEquals(AppState.ENABLED, enabledApp.getAppState());
    assertEquals(AppState.DISABLED, disabledApp.getAppState());
}

@Test
public void bulkSummary_reportsPartialSuccessAccurately() {
    OperationResult ok = new OperationResult("com.a", "A", OperationType.DISABLE, AppState.ENABLED, AppState.DISABLED, true, ErrorType.NONE, "", 1L);
    OperationResult fail = new OperationResult("com.b", "B", OperationType.DISABLE, AppState.ENABLED, AppState.ENABLED, false, ErrorType.INSUFFICIENT_PRIVILEGE, "denied", 2L);

    BulkOperationSummary summary = new BulkOperationSummary(OperationType.DISABLE, Arrays.asList(ok, fail));
    assertFalse(summary.isAllSuccess());
    assertTrue(summary.isPartialSuccess());
    assertEquals(1, summary.getSuccessCount());
    assertEquals(1, summary.getFailureCount());
}
```

**Pattern:** Tạo đối tượng input → gọi method → assert trạng thái kết quả. Không cần Android Context.

---

### 4.2. Unit Test — test giá trị đặc biệt / edge case

**Ví dụ từ `Nexora`:**

```java
@Test
public void batteryInfo_distinguishesZeroFromUnavailable() {
    BatteryInfo zeroBattery = new BatteryInfo(
            0, DISCHARGING, NONE, 0.0f, 3700, "Li-ion", GOOD, 0, 0, UNAVAILABLE_LONG, "");
    assertTrue(zeroBattery.hasPercentage());
    assertFalse(zeroBattery.hasChargeTimeRemaining());

    BatteryInfo unavailableBattery = new BatteryInfo(
            UNAVAILABLE_INT, UNKNOWN, UNKNOWN, UNAVAILABLE_FLOAT, UNAVAILABLE_INT, null, UNKNOWN,
            UNAVAILABLE_INT, UNAVAILABLE_INT, UNAVAILABLE_LONG, "");
    assertFalse(unavailableBattery.hasPercentage());
    assertFalse(unavailableBattery.hasTemperature());
}
```

**Pattern:** Test các giá trị biên (zero, null, empty, unavailable) để đảm bảo model xử lý đúng edge case.

---

### 4.3. Robolectric Test — test Context, Resources, Activity, Navigation

**Ví dụ từ `shizuku-manager`:**

```java
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class ExampleRobolectricTest {

    @Test
    public void readStringFromContext_matchesAppName() {
        Context context = ApplicationProvider.getApplicationContext();
        String appName = context.getString(R.string.app_name);
        assertEquals("Shizuku Manager", appName);
    }

    @Test
    public void safetyGuard_protectsSelfAndCriticalSystemPackages() {
        Context context = ApplicationProvider.getApplicationContext();
        PackageSafetyGuard guard = new PackageSafetyGuard(context);
        assertTrue(guard.isSelfPackage(context.getPackageName()));
        assertTrue(guard.isCriticalSystemPackage("android"));
    }
}
```

**Ví dụ từ `Nexora` — test Activity + Navigation:**

```java
@Test
public void openThemeStudio_fromSettings_doesNotCrash() {
    NexoraApplication app = ApplicationProvider.getApplicationContext();
    // ... setup config ...

    ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
    MainActivity activity = controller.get();

    NavHostFragment navHost = (NavHostFragment) activity.getSupportFragmentManager()
            .findFragmentById(R.id.navHostFragment);
    assertNotNull(navHost);

    navController.navigate(R.id.settingsFragment);
    Robolectric.flushForegroundThreadScheduler();

    View btn = activity.findViewById(R.id.btnOpenThemeStudio);
    assertNotNull(btn);
    btn.performClick();

    assertEquals(R.id.themeCustomizerFragment, navController.getCurrentDestination().getId());
}
```

**Pattern:** Dùng `ApplicationProvider.getApplicationContext()` để lấy Context, dùng `Robolectric.buildActivity().setup()` để khởi tạo Activity, rồi kiểm tra UI/navigation.

---

### 4.4. Unit Test — test validation và formatter (mẫu từ `MusicPlayer`)

```java
@Test
public void testExtractYouTubeVideoId() {
    assertEquals("dQw4w9WgXcQ", YouTubeAnalyzer.extractVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
    assertEquals("dQw4w9WgXcQ", YouTubeAnalyzer.extractVideoId("https://youtu.be/dQw4w9WgXcQ"));
    assertEquals("dQw4w9WgXcQ", YouTubeAnalyzer.extractVideoId("https://youtube.com/shorts/dQw4w9WgXcQ"));
    assertNull(YouTubeAnalyzer.extractVideoId("https://example.com/not-youtube"));
}

@Test
public void testMultiSourceUrlValidation() {
    assertTrue(MultiSourceAnalyzer.isValidHttpUrl("https://www.youtube.com/watch?v=abc"));
    assertTrue(MultiSourceAnalyzer.isValidHttpUrl("https://soundcloud.com/artist/track"));
    assertFalse(MultiSourceAnalyzer.isValidHttpUrl("not a url"));
    assertFalse(MultiSourceAnalyzer.isValidHttpUrl("ftp://example.com/file.mp3"));
    assertFalse(MultiSourceAnalyzer.isValidHttpUrl(""));
}

@Test
public void testTimeFormatter() {
    assertEquals("03:30", TimeFormatter.formatDuration(210_000L));
    assertEquals("00:05", TimeFormatter.formatDuration(5_000L));
    assertEquals("2 phút", TimeFormatter.formatListeningTime(125L));
}

@Test
public void testLanguageTagNormalization() {
    assertEquals("", PreferencesManager.normalizeLanguageTag(null));
    assertEquals("", PreferencesManager.normalizeLanguageTag(""));
    assertEquals("vi", PreferencesManager.normalizeLanguageTag("vi-VN"));
    assertEquals("en", PreferencesManager.normalizeLanguageTag("en-US"));
    assertEquals("id", PreferencesManager.normalizeLanguageTag("in_ID")); // alias in -> id
}
```

**Pattern:** Test nhiều input khác nhau (valid, invalid, null, empty, alias) trong một method test.

---

## 5. CÁC ASSERTION THƯỜNG DÙNG

| Assertion | Ý nghĩa | Ví dụ |
|-----------|---------|-------|
| `assertEquals(expected, actual)` | Hai giá trị bằng nhau | `assertEquals(AppState.ENABLED, app.getAppState())` |
| `assertTrue(condition)` | Điều kiện đúng | `assertTrue(summary.isPartialSuccess())` |
| `assertFalse(condition)` | Điều kiện sai | `assertFalse(summary.isAllSuccess())` |
| `assertNotNull(obj)` | Đối tượng không null | `assertNotNull(navHost)` |
| `assertNull(obj)` | Đối tượng null | `assertNull(YouTubeAnalyzer.extractVideoId("bad url"))` |
| `assertNotEquals(a, b)` | Hai giá trị khác nhau | `assertNotEquals(Color.WHITE, ...)` |

---

## 6. LỜI KHIẾU KHI VIẾT TEST

1. **Không sửa source code production** chỉ để phục vụ test. Chỉ thêm file test mới vào `src/test/`.
2. **Viết theo logic thực tế của tính năng mới**, không copy máy móc từ dự án cũ. Mỗi tính năng có edge case riêng.
3. **Kiểm tra edge case:** null, empty, zero, unavailable, URL sai định dạng, input rỗng.
4. **Không mutate input:** Không làm thay đổi dữ liệu gốc sau khi test.
5. **Tên method test mô tả rõ:** `methodName_scenario_expectedResult` (ví dụ: `extractVideoId_invalidUrl_returnsNull`).

---

## 7. CÁCH CHẠY TEST

```bash
# Tại thư mục dự án
./gradlew test

# Xem báo cáo HTML
# Mở file: app/build/reports/tests/test/index.html
```

---

## 8. LƯU Ý KHI ÁP DỤNG VÀO MUSICPLAYER

Bắt đầu với các class logic thuần nhất (không cần Android Context):

1. `util.TimeFormatterTest` — định dạng thời gian bài hát
2. `util.PreferencesManagerTest` — normalize language tag
3. `data.network.YouTubeAnalyzerTest` — extractVideoId với nhiều dạng URL YouTube
4. `data.download.MultiSourceAnalyzerTest` — isValidHttpUrl, detectSourceName, looksLikePlaylistUrl
5. `player.PlaybackControllerTest` — trạng thái phát, repeat mode (none/one/all)
6. `util.ThemeStudioManagerTest` — 12 preset theme có màu sắc khác nhau

---

*Lưu file này vào gốc workspace để lưu trữ dài hạn. Nếu cần tra cứu lại, hãy mở file TESTING_METHOD_GUIDE.md.*
