# GameSpace Burn-In Guard

[crDroid GameSpace](https://github.com/crdroidandroid/android_packages_apps_GameSpace)
(브랜치 `14.0`, Android 14)를 단독 Gradle로 빌드 가능한 앱으로 옮기고, **OLED 번인 방지 /
방치형 절전 모드**를 추가한 Magisk·KernelSU 모듈입니다.

게임 세션 중 핸들(게임 바)을 펼쳤을 때의 **화면 보호(Burn-in guard)** 버튼, 패널 타일,
또는 설정된 유휴 시간이 지나면 자동으로 다음 중 하나가 작동합니다. 가드 중에도 핸들을
펼쳐 같은 버튼으로 즉시 해제할 수 있습니다.

| 모드 | 동작 | 해제 방법 |
|---|---|---|
| **모드 1 — Galaxy 스타일** | 불투명도 설정 가능한 검은 오버레이(80–100%)로 화면을 가리고, **정중앙**에 흐린 시계·배터리(충전 중이면 ⚡ 표시)·현재 실행 중인 게임의 런처 아이콘이 담긴 잠금 링 표시. 화면 켜짐 유지, 표시는 움직이지 않음. 터치는 모두 차단 | 링을 눌러 드래그 → 드래그 거리만큼 확대, 원본의 2.5배 도달 시 해제. 전원 키 잠금도 해제 취급 |
| **모드 2 — Xiaomi 스타일** | 루트로 백라이트 노드에 `0`을 기록해 물리 소등(게임·GPU 파이프라인은 살아있음). 투명 터치 차단 오버레이 사용. **터치하면 화면이 약 6% 밝기로 희미하게 보였다가 5초 후 재소등**(시계 확인용, 터치만으로는 절대 해제되지 않음). 노드 쓰기 실패 시 모드 1로 자동 폴백 | 볼륨키 더블 누르기/길게 누르기, 링 드래그 확대(모드 1과 동일), 전원 키 잠금 |

화면이 이미 꺼진 상태(디스플레이 타임아웃 선행)에서는 자동 진입하지 않으며, 진입 시점에
노드가 꺼져 있으면 사용자 밝기 설정값을 원복값으로 캐싱해 해제 후 검은 화면에 남지 않습니다.
가드 중 전원 키로 화면을 끄는 것은 명백한 사용자 의도로 간주하여 **가드가 자동 해제**됩니다
(원복만 수행하고 화면을 다시 켜지 않으므로, 깨웠을 때 화면이 정상 복귀하고 다시 가드가
걸리지 않습니다).

동작 중 추가 절전(설정에서 토글):

- **CPU/GPU 클럭 상한** — `scaling_max_freq` 및 GPU 클럭 노드를 설정 비율(기본 50%)로 제한(클러스터 하드 하한까지), 해제 시 원복. MTK 기기는 벤더 PowerHal이 직접 쓰기를 되돌리기 때문에 검증 후 `hard_userlimit_max_cpu_freq`(PPM)으로 폴백합니다. GPU 노드가 쓰기를 거부하는 기기(begonia 등)는 조용히 건너뜁니다
- **주사율 60Hz 임시 고정** — `min/peak_refresh_rate`를 루트로 내려놓고 해제 시 원복
- **자동 복원 워치독(선택)** — 최대 잠금 시간을 지정하면 그 시간 후 자동 해제(꺼져 있던 화면이 켜지며 풀림). 기본은 **없음(무제한)** — 사용자가 해제할 때까지 무한정 꺼져 있습니다. 가드 중 프로세스가 죽는 경우는 세션 시작 시 마커 기반 자동 복원이 처리하므로, 무제한이어도 소등이 영구 방치되지 않습니다

유휴 자동 진입은 `InputManager.monitorGestureInput`(서명 권한 `MONITOR_INPUT`)으로 실제 터치를
감지합니다. 권한을 받지 못한 구성에서는 루트 `dumpsys power`의 최종 사용자 활동 시각으로
폴백하는데, 이 값은 `uptimeMillis`(절전 시간 제외) 기준이므로 유휴 판정도 같은 기준에서
이루어집니다(기준을 섞으면 절전한 기기에서 터치가 영원히 반영되지 않아 플레이 중에도 진입합니다).
화면이 꺼져 있는 동안에는 진입을 시도하지 않고 깨어난 뒤 타이머를 다시 채웁니다.
가드를 해제하면 `PowerManager.userActivity`(서명 권한 `USER_ACTIVITY`)로 시스템 화면 타임아웃
카운트다운을 갱신해, 가드가 `KEEP_SCREEN_ON`으로 붙잡고 있던 만료된 카운트다운이 해제 직후
dim→소등 연쇄를 타는 일이 없습니다.

## 빌드

```bash
# Windows(Git Bash) / Linux 공통. JDK 17+, Android SDK(platforms;android-35) 필요
bash build.sh
# → dist/GameSpace-BurnInGuard-14.0-bg1.zip
```

`app/platform.jks`(AOSP 공개 testkey)로 서명되므로 crDroid 등 testkey 롬에 시스템
오버레이로 설치됩니다. `versionCode 999999`로 ROM 번들보다 항상 우선 설치됩니다.

## 설치

Magisk/KernelSU 앱에서 zip을 플래시하면 설치 스크립트가 `pm path io.chaldeaprjkt.gamespace`로
기존 GameSpace의 실제 파티션(`/system_ext` · `/system` · `/product`)을 감지해 그 자리에
오버레이합니다. 재부팅 후 게임 공간 설정 → **번인 방지 및 방치형 절전**에서 모드를 선택하세요.

```bash
adb push dist/GameSpace-BurnInGuard-14.0-bg1.zip /data/local/tmp/
adb shell su -c "magisk --install-module /data/local/tmp/GameSpace-BurnInGuard-14.0-bg1.zip"
adb reboot
```

> **셀프 빌드/자체 서명 롬 주의**: ROM이 AOSP 공개 testkey가 아닌 자체 플랫폼 키로
> GameSpace를 서명했다면, 첫 부팅에서 PackageManager가 구 레코드와 서명 불일치를
> 감지해 레코드를 정리하면서 스캔을 한 번 거부합니다. 동봉된 `service.sh`가 부팅 직후
> `pm install -r`로 모듈 APK를 직접 설치해 이 과정을 자동 통과시킵니다. 수동으로는:
>
> ```bash
> APK=$(adb shell su -c "find /data/adb/modules/gamespace_burnin_guard -name GameSpace.apk" | tr -d '\r' | head -1)
> adb shell su -c "pm install -r $APK"
> ```
>
> (레코드가 정리된 뒤 재부팅하면 시스템 디렉터리 스캔도 정상 통과합니다.)

## 왜 루트를 쓰는가 (rootless 불가 판정, begonia 실측)

앱을 `priv_app`로 설치하고 Magisk `sepolicy.rule`(런타임 allow 주입) + 부팅 시 노드
chmod를 줄여 보면 루트 없이 백라이트/클럭 쓰기가 될 것 같지만, 실측 결과 **불가**입니다:
카테고리 없는 `priv_app:s0` 컨텍스트에서는 쓰기가 성공하지만, 실제 앱은 zygote가 uid별로
짜주는 MLS 카테고리(`priv_app:s0:cXXX,cYYY`)를 항상 지니며, 커널의
`mlsconstrain appdomain`이 "카테고리 있는 주체의 s0 파일 쓰기"를 **permissive와 무관하게**
막습니다. mlsconstrain은 컴파일된 정책이라 Magisk의 런타임 정책 패치(allow 벡터만 수정
가능)로 우회할 수 없고, 노드 라벨을 앱 카테고리로 맞추면 반대로 s0에서 쓰는 lights
HAL이 막힙니다. ROM sepolicy 재빌드 영역이므로 모듈 범위 밖입니다.
따라서 서명 권한으로 바꿀 수 있는 부분(`dumpsys power` 폴백 → `MONITOR_INPUT`,
주사율 settings → `WRITE_SETTINGS`, 타임아웃 갱신 → `USER_ACTIVITY`)만 API로 옮기고,
sysfs/PPM 쓰기는 계속 `su`를 씁니다 — Magisk 앱에서 GameSpace를 "항상 허용"으로
지정하면 더 이상 알림이 뜨지 않습니다.

## 문제 복구

- **부트루프**: 안전 모드(부팅 중 볼륨 아래 유지)로 진입하거나, 복구모드/adb에서
  `su -c 'rm -rf /data/adb/modules/gamespace_burnin_guard'` 후 재부팅.
  모듈 디렉터리에 `disable` 빈 파일을 만들어 임시 비활성화도 가능합니다.
- **화면이 꺼진 채로 남음**(모듈 강제 종료 등 특수 상황): 가드 중 프로세스가 강제 종료되면(force-stop·크래시)
  백라이트·클럭·주사율 복원이 실행되지 않을 수 있는데, 다음 게임 세션 시작 때 마커 파일로 이를 감지해 **자동 복원**합니다.
  세션을 다시 열기 어렵다면 백라이트 노드에 직접 쓰면 됩니다.

  ```bash
  adb shell su -c 'cat /sys/class/leds/lcd-backlight/max_brightness'   # 노드 위치·최대값 확인
  adb shell su -c 'echo 255 > /sys/class/leds/lcd-backlight/brightness'
  ```

- **언인스톨**: Magisk 앱에서 모듈 삭제(또는 모듈 디렉터리 제거) 후 재부팅하면 ROM 번들
  GameSpace가 그대로 돌아옵니다.

## 저장소 구조

```
app/                  GameSpace 앱 (crDroid 14.0 포크 + burnin 패키지)
stubs/                compileOnly 숨은 API 스텁 (런타임에는 실제 프레임워크 사용)
settingslib-compat/   SettingsLib/lineageos.preference 호환 쉼 (APK에 번들)
magisk-module/        module.prop, customize.sh, system_ext 스테이징
build.sh              릴리스 빌드 + zip 조립
.github/workflows/    태그(v*) push 시 CI 빌드·릴리스
```

## 라이선스 · 저작 표기

Apache-2.0 ([LICENSE](LICENSE)). 상용 저작 및 수정 내역은 [NOTICE](NOTICE) 참조.
