# 문자(SMS/MMS) 서버 저장

SoCool(assistant·lite 플레이버) · SIM Tools(full 플레이버) 앱이 **문자 앱 알림**이 뜰 때 그 알림에서 발신자·본문·시각을 잡아
Supabase 프로젝트 `gpqlximhoqdybcewdfde`의 `public.sms_messages` 에 저장하고, 외부(피클 등)는 별도 읽기 창구로 새 문자를 가져갑니다.

- 문자함(content://sms·mms)은 읽지 않으며 문자 권한(RECEIVE_SMS·READ_SMS·RECEIVE_MMS)도 없습니다(구글 Play 프로텍트 설치 차단 원인이라 제거).
- 필요한 권한: **알림 접근**(카톡 도우미와 같은 KakaoListener) 하나. 발신자 이름 → 번호 변환에 기존 연락처 권한을 씁니다(없으면 이름 그대로).
- 알림 접근이 없는 SoCool-Bare 빌드에서는 동작하지 않습니다.

## 구조

| 경로 | 용도 | 인증 | 키를 가진 곳 |
|---|---|---|---|
| `POST https://gpqlximhoqdybcewdfde.supabase.co/functions/v1/sms-ingest` | 저장(쓰기 전용, 저장된 문자를 돌려주지 않음) | 헤더 `x-sms-ingest-key` = 시크릿 `SMS_INGEST_KEY` | 폰(앱에서 '활성화 코드'로 1회 입력, APK 안에는 없음) |
| `GET/POST https://gpqlximhoqdybcewdfde.supabase.co/functions/v1/sms-read` | 조회(읽기 전용) | 헤더 `x-sms-read-key` = 시크릿 `SMS_READ_KEY` | 피클(서버 측)만 |
| 테이블 `public.sms_messages` | 보관 | RLS 켜짐·정책 없음·anon/authenticated 권한 회수 → service role(Edge Function)만 | — |

- 앱에 들어 있는 publishable/anon 키로는 이 테이블을 읽거나 쓸 수 없습니다.
- 쓰기 키가 유출돼도 읽기는 불가능합니다(쓰기 창구는 건수만 돌려줌). 읽기 키는 앱에 넣지 않습니다.
- 두 함수 모두 키를 확인할 수 없으면 `503 not configured`, 키가 틀리면 `403 forbidden` 입니다.

## 1) 테이블 (이미 적용됨)

`supabase/migrations/20261218000000_sms_messages.sql` — 직접 다시 적용하려면 SQL Editor 에 그대로 붙여 넣거나:

```bash
supabase db push --project-ref gpqlximhoqdybcewdfde
```

## 2) Edge Function (이미 배포됨, verify_jwt=false — 함수가 자체 키로 인증)

```bash
supabase functions deploy sms-ingest --project-ref gpqlximhoqdybcewdfde --no-verify-jwt
supabase functions deploy sms-read   --project-ref gpqlximhoqdybcewdfde --no-verify-jwt
```

## 3) 키 (Supabase Vault 에 등록됨)

키는 `supabase/migrations/20261218010000_sms_keys_vault.sql` 이 Vault 에 무작위로 만들어 두었습니다(값은 저장소에 없음).
Vault 시크릿은 Edge Function 의 `Deno.env` 로 들어가지 않으므로, 함수는 service role 전용 RPC `public.sms_key_ok(name, given)` 로
키가 맞는지만 확인합니다(키 값은 돌려주지 않고 true/false 만). Edge Function 시크릿에 같은 이름이 있으면 그쪽이 우선합니다.

값 확인(SQL Editor):

```sql
select name, decrypted_secret from vault.decrypted_secrets where name in ('SMS_INGEST_KEY','SMS_READ_KEY');
```

키 교체(유출 의심 시):

```sql
select vault.update_secret((select id from vault.secrets where name = 'SMS_READ_KEY'), encode(extensions.gen_random_bytes(24), 'hex'));
```

(SMS_INGEST_KEY 를 바꾸면 폰에서 '문자 서버 저장'을 껐다가 새 코드로 다시 켜야 합니다.)

## 4) 폰에서 켜기

SoCool(또는 SIM Tools) → 화면 오른쪽 위 ⋯ → 권한 정보 → **문자 서버 저장** 스위치 →
활성화 코드(`SMS_INGEST_KEY`) 입력 → (꺼져 있으면) 알림 접근 허용 → 배터리 최적화 예외 허용.

- 알림 접근 설정이 회색으로 막혀 있으면(안드로이드 13+ 직접 설치 앱): 앱 정보 → ⋮ → 제한된 설정 허용 후 다시 켜기.
- 켠 뒤 새로 오는 문자부터 저장됩니다(지난 문자는 올리지 않음).
- 문자 앱(삼성 메시지 등) 알림을 끄거나 잠금화면 '내용 숨기기'처럼 알림에 본문이 없으면 본문을 저장할 수 없습니다.
- 삼성: 설정 → 배터리 → 백그라운드 사용 한도 → 절전 예외 앱에 추가 권장.

### 알림에서 잡는 방법
- 대상 앱: com.samsung.android.messaging, com.google.android.apps.messaging, com.android.mms, com.samsung.android.app.messaging,
  com.sec.android.app.messaging + 기기의 기본 문자 앱. 카톡 도우미의 메신저별 켜기/끄기와 무관하고, 답장 버튼이 없는 알림도 받습니다.
- MessagingStyle(android.messages)이 있으면 메시지마다 한 행(각자 시각). 내가 보낸 답장(보낸 사람 없음)은 뺍니다.
- 없으면 EXTRA_BIG_TEXT(전체) → EXTRA_TEXT → EXTRA_TEXT_LINES 순으로 본문, 제목이 발신자.
- 그룹 요약 알림은 2.5초 기다렸다가 같은 그룹의 개별 알림이 없을 때만 씁니다(첫 문자가 요약 알림으로만 와도 저장).
- 발신자: 알림의 tel: 주소 → 번호 모양 제목 → 연락처 이름으로 번호 찾기 → 못 찾으면 표시 이름.
- 시각(received_at): 메시지 시각 → 알림 when → 알림 게시 시각. sent_at 은 비움.
- 중복: 앱이 같은 발신자·본문을 60초 안에 다시 보면 건너뛰고, 서버 msg_hash 유니크 제약이 한 번 더 거릅니다.
- 회선: 알림 부제·채널 이름에 'SIM 1/2' 가 있을 때만 sim_slot(0/1). subscription_id·recipient·is_esim·carrier 는 비어 있습니다.

## 5) 조회 (피클)

```bash
curl -s "https://gpqlximhoqdybcewdfde.supabase.co/functions/v1/sms-read?after_id=0&limit=100" \
  -H "x-sms-read-key: $SMS_READ_KEY"
```

파라미터(모두 선택): `after_id`(이 id 보다 큰 것만, 기본 0) · `limit`(1~500, 기본 100) · `since`(ISO 시각, received_at 기준) ·
`sender`(발신번호 일부) · `slot`(0/1) · `esim`(true/false). POST 로 같은 이름의 JSON 본문을 보내도 됩니다.

응답:

```json
{ "ok": true, "count": 2, "next_after_id": 42,
  "rows": [ { "id": 41, "kind": "sms", "sender": "15881234", "body": "...", "subject": null, "has_attachment": false,
              "received_at": "2026-12-18T02:03:04+00:00", "sent_at": "2026-12-18T02:03:01+00:00",
              "sim_slot": 1, "subscription_id": null, "recipient": null, "is_esim": null, "carrier": null,
              "source": "realtime", "created_at": "..." } ] }
```

주기 조회는 마지막으로 받은 `next_after_id` 를 저장해 두고 다음에 `after_id` 로 넘기면 새 문자만 옵니다
(늦게 올라온 누락분도 새 id 를 받으므로 빠지지 않습니다).

## 컬럼

`id`, `msg_hash`(중복 방지 유니크), `kind`(sms/mms), `sender`, `body`, `subject`, `has_attachment`, `received_at`, `sent_at`,
`sim_slot`, `subscription_id`, `recipient`(기기가 번호를 알려 줄 때만), `is_esim`, `carrier`(회선 표시 이름), `source`(realtime/sync),
`device`, `created_at`.

중복 기준: `sha256(kind | 발신번호 숫자(+82→0) | 기준시각(SMS 는 문자센터 발신 시각, 초) | 본문 [| MMS message-id])`.

## 회선 구분

알림 방식에서는 회선 정보가 알림에 'SIM 1/2' 로 표시될 때만 `sim_slot` 이 채워집니다. `is_esim`·`recipient` 는 이전(문자함 읽기) 방식에서만 채워졌던 칸입니다.
