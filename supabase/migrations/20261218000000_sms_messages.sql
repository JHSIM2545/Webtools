-- 휴대폰 수신 문자(SMS/MMS) 보관 테이블.
-- 쓰기: Edge Function sms-ingest (헤더 x-sms-ingest-key) → service role 로 insert
-- 읽기: Edge Function sms-read   (헤더 x-sms-read-key)   → service role 로 select
-- anon / authenticated 역할은 이 테이블에 아무 권한도 없다(RLS 켜고 정책 없음 + 권한 회수).
create table if not exists public.sms_messages (
  id              bigint generated always as identity primary key,
  msg_hash        text        not null unique,          -- 중복 방지: sha256(kind|발신번호(숫자)|기준시각(초)|본문[|mms id])
  kind            text        not null default 'sms' check (kind in ('sms','mms')),
  sender          text        not null,                 -- 발신번호(원문)
  body            text        not null default '',      -- 본문 (MMS 는 텍스트 파트만)
  subject         text,                                 -- MMS 제목
  has_attachment  boolean     not null default false,   -- MMS 에 그림 등 텍스트 외 파트가 있었는지
  received_at     timestamptz not null,                 -- 폰이 받은 시각
  sent_at         timestamptz,                          -- 문자센터 발신 시각(SMS)
  sim_slot        smallint,                             -- 0/1 (기기가 알려 줄 때만)
  subscription_id integer,                              -- 안드로이드 subscription id
  recipient       text,                                 -- 수신 회선 번호(기기가 알려 줄 때만)
  is_esim         boolean,                              -- 수신 회선이 eSIM 인지
  carrier         text,                                 -- 회선 표시 이름/통신사
  source          text        not null default 'sync' check (source in ('realtime','sync')),
  device          text,                                 -- 올린 기기 식별(앱이 만든 임의 id)
  created_at      timestamptz not null default now()
);

create index if not exists sms_messages_received_at_idx on public.sms_messages (received_at desc);
create index if not exists sms_messages_sender_idx on public.sms_messages (sender);

alter table public.sms_messages enable row level security;
revoke all on table public.sms_messages from anon, authenticated;
revoke all on sequence public.sms_messages_id_seq from anon, authenticated;

comment on table public.sms_messages is '휴대폰 수신 문자(SMS/MMS). 쓰기는 Edge Function sms-ingest, 읽기는 sms-read 만(둘 다 service role). anon/authenticated 접근 없음.';
