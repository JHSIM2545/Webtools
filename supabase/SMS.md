# 문자(SMS/MMS) 서버 저장

SoCool(assistant 플레이버) · SIM Tools(full 플레이버) 앱이 폰으로 받은 문자를 Supabase 프로젝트 `gpqlximhoqdybcewdfde`의
`public.sms_messages` 에 저장하고, 외부(피클 등)는 별도 읽기 창구로 새 문자를 가져갑니다.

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
활성화 코드(`SMS_INGEST_KEY`) 입력 → SMS 권한 허용 → 배터리 최적화 예외 허용.

- 안드로이드 13 이상에서 직접 설치한 APK 는 SMS 권한이 '제한된 설정'일 수 있습니다:
  앱 정보 → ⋮ → 제한된 설정 허용 → 권한 → SMS 허용.
- 처음 켜면 지난 30일 수신 문자까지 올립니다. 이후는 실시간 + 누락분.
- 삼성: 설정 → 배터리 → 백그라운드 사용 한도 → 절전 예외 앱에 추가 권장.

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
              "sim_slot": 1, "subscription_id": 3, "recipient": "", "is_esim": true, "carrier": "업무",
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

`is_esim` 이 가장 확실합니다(eSIM = 업무 010-8067-xxxx, 물리 유심 = 개인 010-2704-xxxx).
`recipient` 는 통신사가 번호를 유심에 기록하지 않으면 비어 있을 수 있습니다. `sim_slot` 은 기기마다 0/1 이 다를 수 있습니다.
