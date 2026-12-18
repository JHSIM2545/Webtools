-- 문자 저장/조회 키를 Supabase Vault 에 보관하고, Edge Function 이 키가 맞는지만 확인할 수 있게 한다.
-- (Vault 시크릿은 Edge Function 의 Deno.env 로 들어가지 않는다 → 함수가 이 RPC 로 확인. Deno.env 에 같은 이름이 있으면 그쪽이 우선)
-- 키 값 자체는 돌려주지 않고 true/false 만 돌려준다. service_role 만 실행 가능.

-- 1) 키 생성(이미 있으면 건너뜀). 값 확인: select name, decrypted_secret from vault.decrypted_secrets where name like 'SMS_%';
do $$
begin
  if not exists (select 1 from vault.secrets where name = 'SMS_INGEST_KEY') then
    perform vault.create_secret(encode(extensions.gen_random_bytes(24), 'hex'), 'SMS_INGEST_KEY', '문자 저장(sms-ingest) 키 = 폰 활성화 코드');
  end if;
  if not exists (select 1 from vault.secrets where name = 'SMS_READ_KEY') then
    perform vault.create_secret(encode(extensions.gen_random_bytes(24), 'hex'), 'SMS_READ_KEY', '문자 조회(sms-read) 키 = 피클 주기 조회');
  end if;
end $$;

-- 2) 확인 함수
create or replace function public.sms_key_ok(p_name text, p_given text)
returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare v text;
begin
  if p_name not in ('SMS_INGEST_KEY', 'SMS_READ_KEY') or p_given is null or length(p_given) < 16 then
    return false;
  end if;
  select decrypted_secret into v from vault.decrypted_secrets where name = p_name limit 1;
  return v is not null and length(v) >= 16
     and extensions.digest(v, 'sha256') = extensions.digest(p_given, 'sha256');
end $$;

revoke all on function public.sms_key_ok(text, text) from public, anon, authenticated;
grant execute on function public.sms_key_ok(text, text) to service_role;
