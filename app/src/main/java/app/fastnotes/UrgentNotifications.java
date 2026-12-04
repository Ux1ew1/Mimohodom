package app.fastnotes;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import java.time.ZoneId;

final class UrgentNotifications {
  static final String ACTION = "app.fastnotes.URGENT_DEADLINE";
  static final String ENABLED = "urgentNotifications";
  static final String LEAD = "urgentLead";
  private static final String CHANNEL = "urgent_deadlines";
  private static final int NOTIFICATION_ID = 1;
  private static final long[] VIBRATION = {0, 180, 160, 180, 160, 550};
  private static final int[] LEADS = {1440, 720, 180, 60, 15};
  private static final String[] LABELS = {
      "За 1 день", "За 12 часов", "За 3 часа", "За 1 час", "За 15 минут"
  };

  private UrgentNotifications() {}

  private static SharedPreferences settings(Context context) {
    return context.getSharedPreferences("settings", Context.MODE_PRIVATE);
  }

  static String[] labels(boolean allowDefault) {
    if (!allowDefault) return LABELS.clone();
    String[] labels = new String[LABELS.length + 1];
    labels[0] = "Как в настройках";
    System.arraycopy(LABELS, 0, labels, 1, LABELS.length);
    return labels;
  }

  static int index(int minutes) {
    for (int i = 0; i < LEADS.length; i++) if (LEADS[i] == minutes) return i;
    return 0;
  }

  static int minutes(int index) {
    return LEADS[index];
  }

  static int cleanLead(int lead) {
    for (int valid : LEADS) if (valid == lead) return lead;
    return -1;
  }

  static int defaultLead(Context context) {
    return LEADS[index(settings(context).getInt(LEAD, LEADS[0]))];
  }

  private static PendingIntent alarm(Context context, long id, long deadline) {
    Intent intent = new Intent(context, ReminderReceiver.class)
        .setAction(ACTION)
        .setData(Uri.parse("fastnotes://urgent/" + id))
        .putExtra("id", id)
        .putExtra("deadline", deadline);
    return PendingIntent.getBroadcast(context, 0, intent,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
  }

  private static String tag(long id) {
    return "urgent-deadline-" + id;
  }

  static synchronized void cancel(Context context, long id) {
    context.getSystemService(AlarmManager.class).cancel(alarm(context, id, 0));
    context.getSystemService(NotificationManager.class).cancel(tag(id), NOTIFICATION_ID);
  }

  static synchronized void schedule(Context context, long id) {
    try (Store store = new Store(context)) {
      Note note = store.note(id);
      long now = System.currentTimeMillis();
      if (!eligible(context, note, now)) {
        cancel(context, id);
      } else if (!store.urgentDelivered(id, note.reminder)) {
        Reminders.arm(context, Math.max(now, trigger(context, note)), alarm(context, id, note.reminder));
      }
    }
  }

  static void restore(Context context) {
    if (settings(context).getBoolean(ENABLED, false)) channel(context);
    try (Store store = new Store(context)) {
      for (Note note : store.importantNotes()) schedule(context, note.id);
    }
  }

  private static boolean eligible(Context context, Note note, long now) {
    return note != null && note.important && !note.importantDone && note.trashed == 0
        && note.reminder > now && settings(context).getBoolean(ENABLED, false);
  }

  private static long trigger(Context context, Note note) {
    int lead = note.urgentLead == -1 ? defaultLead(context) : LEADS[index(note.urgentLead)];
    return note.reminder - lead * 60_000L;
  }

  private static void channel(Context context) {
    NotificationChannel channel = new NotificationChannel(
        CHANNEL, "Тревожные уведомления", NotificationManager.IMPORTANCE_HIGH);
    channel.setVibrationPattern(VIBRATION);
    channel.enableVibration(true);
    channel.setSound(null, null);
    context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
  }

  static synchronized void receive(Context context, long id, long deadline) {
    try (Store store = new Store(context)) {
      Note note = store.note(id);
      long now = System.currentTimeMillis();
      if (!eligible(context, note, now) || deadline != note.reminder
          || store.urgentDelivered(id, deadline)) return;
      long at = trigger(context, note);
      if (at > now) {
        Reminders.arm(context, at, alarm(context, id, deadline));
        return;
      }

      NotificationManager manager = context.getSystemService(NotificationManager.class);
      if (!manager.areNotificationsEnabled()) return;
      channel(context);
      if (manager.getNotificationChannel(CHANNEL).getImportance() == NotificationManager.IMPORTANCE_NONE)
        return;

      String when = "Срок сдачи · " + ReminderBatch.label(deadline, ZoneId.systemDefault());
      PendingIntent open = PendingIntent.getActivity(context, 0,
          new Intent(context, MainActivity.class)
              .setData(Uri.parse("fastnotes://note/" + id))
              .putExtra("note", id),
          PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
      manager.notify(tag(id), NOTIFICATION_ID, new Notification.Builder(context, CHANNEL)
          .setSmallIcon(R.drawable.ic_notification)
          .setContentTitle(note.title)
          .setContentText(when)
          .setContentIntent(open)
          .setAutoCancel(true)
          .setVisibility(Notification.VISIBILITY_PRIVATE)
          .setTimeoutAfter(deadline - now)
          .build());
      store.markUrgentDelivered(id, deadline, now);
    }
  }
}
