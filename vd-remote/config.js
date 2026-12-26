// 배포 전에 이 세 값만 바꾸면 됩니다. publishable(anon) 키는 공개돼도 되는 키입니다. service_role 키는 절대 넣지 마세요.
window.VD_CONFIG = {
  SUPABASE_URL: "https://rgamgjdnhunzzwzsbnbs.supabase.co",
  SUPABASE_KEY: "sb_publishable_hnBcVEuMXFRdFRqJhOM0OQ_rp72JywU",
  // AI 에이전트 서버 주소(Cloudflare Tunnel 등). 비워 두면 직접 제어만 쓸 수 있습니다.
  AGENT_URL: "",
  // WebRTC 연결용. 사내망·LTE 처럼 직접 연결이 안 되는 곳은 TURN 을 추가하세요.
  ICE_SERVERS: [{ urls: "stun:stun.l.google.com:19302" }],
};
