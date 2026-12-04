package app.fastnotes;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns the current update operation while the activity is recreated or off screen. */
final class AppUpdateFlow {
  static final AppUpdateFlow INSTANCE = new AppUpdateFlow();

  enum Phase {
    IDLE, CHECKING, CHECK_FINISHED, CHECK_FAILED, AVAILABLE,
    CONNECTING, RETRYING, DOWNLOADING, VERIFYING, READY, DOWNLOAD_FAILED
  }

  record State(Phase phase, AppUpdateManifest update, long downloaded, String detail) {
    boolean busy() {
      return switch (phase) {
        case CHECKING, CONNECTING, RETRYING, DOWNLOADING, VERIFYING -> true;
        default -> false;
      };
    }
  }

  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private final Set<Runnable> listeners = new HashSet<>();
  private State state = new State(Phase.IDLE, null, 0, "");

  private AppUpdateFlow() {}

  State state() {
    return state;
  }

  void observe(Runnable listener) {
    listeners.add(listener);
    listener.run();
  }

  void removeObserver(Runnable listener) {
    listeners.remove(listener);
  }

  void check(Context context) {
    if (state.busy()) return;
    Context app = context.getApplicationContext();
    publish(Phase.CHECKING, null, 0, "");
    worker.execute(() -> {
      try {
        long installed = AppUpdates.versionCode(app.getPackageManager().getPackageInfo(app.getPackageName(), 0));
        AppUpdateManifest update = AppUpdates.check(app, installed);
        if (update == null || update.versionCode() <= installed) {
          post(Phase.CHECK_FINISHED, null, 0, update == null
              ? "Пока нет выпусков для Android" : "Установлена актуальная версия");
        } else {
          post(Phase.AVAILABLE, update, 0, "");
        }
      } catch (Exception e) {
        Log.w("AppUpdates", "Update check failed", e);
        post(Phase.CHECK_FAILED, null, 0, AppUpdates.failureDetail(e, false));
      }
    });
  }

  void download(Context context) {
    if (state.phase() != Phase.AVAILABLE && state.phase() != Phase.DOWNLOAD_FAILED) return;
    AppUpdateManifest update = state.update();
    Context app = context.getApplicationContext();
    publish(Phase.CONNECTING, update, 0, "");
    worker.execute(() -> {
      try {
        AppUpdates.download(app, update, (stage, downloaded) -> {
          Phase phase = switch (stage) {
            case CONNECTING -> Phase.CONNECTING;
            case RETRYING -> Phase.RETRYING;
            case DOWNLOADING -> Phase.DOWNLOADING;
            case VERIFYING -> Phase.VERIFYING;
          };
          post(phase, update, downloaded, "");
        });
        post(Phase.READY, update, update.size(), "");
      } catch (Exception e) {
        Log.w("AppUpdates", "Update download failed", e);
        post(Phase.DOWNLOAD_FAILED, update, 0, AppUpdates.failureDetail(e, true));
      }
    });
  }

  void missingApk() {
    if (state.phase() == Phase.READY) {
      publish(Phase.DOWNLOAD_FAILED, state.update(), 0, "Файл обновления удалён из кэша");
    }
  }

  private void post(Phase phase, AppUpdateManifest update, long downloaded, String detail) {
    main.post(() -> publish(phase, update, downloaded, detail));
  }

  private void publish(Phase phase, AppUpdateManifest update, long downloaded, String detail) {
    State next = new State(phase, update, downloaded, detail);
    if (state.equals(next)) return;
    state = next;
    for (Runnable listener : listeners) listener.run();
  }
}
