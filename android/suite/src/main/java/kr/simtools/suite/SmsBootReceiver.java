package kr.simtools.suite;

/** 부팅·앱 업데이트 뒤 문자 서버 저장 작업 재등록 (SMS_RECEIVED 는 BROADCAST_SMS 로 보호된 SmsReceiver 가 받는다) */
public class SmsBootReceiver extends SmsReceiver {}
