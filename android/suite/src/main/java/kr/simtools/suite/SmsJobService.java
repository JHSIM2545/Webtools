package kr.simtools.suite;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** 문자 서버 저장(SmsSync)의 백그라운드 작업: 15분 주기 · 문자함 변경 감지 · 실패분 재전송 */
public class SmsJobService extends JobService {
    @Override
    public boolean onStartJob(final JobParameters params) {
        final int id = params.getJobId();
        new Thread(() -> {
            boolean retry = false;
            try {
                if (SmsSync.active(this)) {
                    boolean ok = SmsSync.syncNow(getApplicationContext());
                    if (!ok && id != SmsSync.JOB_FLUSH) SmsSync.scheduleFlush(getApplicationContext());
                    retry = !ok && id == SmsSync.JOB_FLUSH;
                    if (id == SmsSync.JOB_CONTENT) SmsSync.scheduleContent(getApplicationContext(), true);   // 콘텐츠 트리거는 한 번 돌면 다시 걸어야 한다
                } else SmsSync.cancelJobs(this);
            } catch (Throwable ignore) {
            } finally { jobFinished(params, retry); }
        }, "sms-job").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        if (params.getJobId() == SmsSync.JOB_CONTENT) SmsSync.scheduleContent(getApplicationContext(), true);
        return params.getJobId() == SmsSync.JOB_FLUSH;
    }
}
