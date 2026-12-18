package kr.simtools.suite;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** 문자 서버 저장(SmsSync)의 백그라운드 작업: 업로드 못 한 큐를 15분마다·인터넷이 될 때 다시 보낸다(문자함은 읽지 않음) */
public class SmsJobService extends JobService {
    @Override
    public boolean onStartJob(final JobParameters params) {
        final int id = params.getJobId();
        new Thread(() -> {
            boolean retry = false;
            try {
                if (SmsSync.enabled(this)) {
                    boolean ok = SmsSync.syncNow(getApplicationContext());
                    if (!ok && id != SmsSync.JOB_FLUSH) SmsSync.scheduleFlush(getApplicationContext());
                    retry = !ok && id == SmsSync.JOB_FLUSH;
                } else SmsSync.cancelJobs(this);
            } catch (Throwable ignore) {
            } finally { jobFinished(params, retry); }
        }, "sms-job").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) { return params.getJobId() == SmsSync.JOB_FLUSH; }
}
