package app.fastnotes;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import java.util.Arrays;

/** Run on a disposable emulator with notifications and exact alarms enabled. */
final class UrgentNotificationsTest {
  private UrgentNotificationsTest() {}

  static void run(Context context) {
    NotificationManager manager = context.getSystemService(NotificationManager.class);
    require(manager.areNotificationsEnabled() && Reminders.exactAllowed(context),
        "Grant notifications and exact alarms before running the delivery test");
    SharedPreferences prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
    boolean wasEnabled = prefs.getBoolean(UrgentNotifications.ENABLED, false);
    int previousLead = prefs.getInt(UrgentNotifications.LEAD, 1440);
    long now = System.currentTimeMillis();
    long first = now + 7_200_000L, next = first + 3_600_000L;
    try (Store store = new Store(context)) {
      long id = store.save(0, "Тест тревожных уведомлений", "", first,
          ReminderPolicy.REPEAT_LIST, -1, ReminderPolicy.encodeTimes(new long[] {first, next}),
          true, 15);
      try {
        prefs.edit().putBoolean(UrgentNotifications.ENABLED, false)
            .putInt(UrgentNotifications.LEAD, 1440).commit();
        UrgentNotifications.receive(context, id, first);
        require(!store.urgentDelivered(id, first), "Disabled setting suppresses delivery");

        prefs.edit().putBoolean(UrgentNotifications.ENABLED, true).commit();
        UrgentNotifications.receive(context, id, first);
        require(!store.urgentDelivered(id, first), "Personal lead takes precedence");
        store.saveImportance(id, null, -1);
        require(store.setImportantDone(id, true), "Explicit completion is stored");
        UrgentNotifications.receive(context, id, first);
        require(!store.urgentDelivered(id, first), "Completed task suppresses delivery");
        require(store.setImportantDone(id, false), "Explicit reopening is stored");

        UrgentNotifications.receive(context, id, next);
        require(!store.urgentDelivered(id, first), "A stale alarm for another date is ignored");
        UrgentNotifications.restore(context);
        for (int attempts = 0; attempts < 50 && !store.urgentDelivered(id, first); attempts++)
          SystemClock.sleep(100);
        require(store.urgentDelivered(id, first), "Restore schedules a real alarm in the open window");
        NotificationChannel channel = manager.getNotificationChannel("urgent_deadlines");
        require(channel != null && channel.shouldVibrate()
            && Arrays.equals(channel.getVibrationPattern(), new long[] {0, 180, 160, 180, 160, 550}),
            "Android channel stores two short pulses and one long pulse");

        require(store.setImportantDone(id, true), "Completing after posting is supported");
        UrgentNotifications.schedule(context, id);
        require(store.setImportantDone(id, false), "Task can be reopened after posting");
        UrgentNotifications.receive(context, id, first);
        require(Arrays.stream(manager.getActiveNotifications())
            .noneMatch(notification -> ("urgent-deadline-" + id).equals(notification.getTag())),
            "Completing dismisses the alert and reopening does not post it again");

        require(store.advanceReminder(id, first, next), "Series advances to its next date");
        UrgentNotifications.receive(context, id, next);
        require(store.urgentDelivered(id, next), "A new date can post its own alert");
        store.trash(id, false);
        UrgentNotifications.schedule(context, id);
        require(Arrays.stream(manager.getActiveNotifications())
            .noneMatch(notification -> ("urgent-deadline-" + id).equals(notification.getTag())),
            "Moving to trash dismisses the alert");
      } finally {
        UrgentNotifications.cancel(context, id);
        store.delete(id);
        prefs.edit().putBoolean(UrgentNotifications.ENABLED, wasEnabled)
            .putInt(UrgentNotifications.LEAD, previousLead).commit();
      }
    }
  }

  private static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }
}
