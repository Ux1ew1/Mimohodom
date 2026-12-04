package app.fastnotes;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.text.format.DateUtils;
import android.util.Log;
import android.view.View;
import android.widget.RemoteViews;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Короткая сводка из локальной базы для рабочего стола. */
public final class TodayWidget extends AppWidgetProvider {
  static final String ACTION_TODAY = "app.fastnotes.action.TODAY";
  private static final String ACTION_REFRESH = "app.fastnotes.widget.REFRESH";
  private static final ExecutorService updates = Executors.newSingleThreadExecutor();

  static void refresh(Context context) {
    AppWidgetManager manager = AppWidgetManager.getInstance(context);
    if (manager.getAppWidgetIds(new ComponentName(context, TodayWidget.class)).length == 0) return;
    context.sendBroadcast(new Intent(context, TodayWidget.class).setAction(ACTION_REFRESH));
  }

  @Override
  public void onReceive(Context context, Intent intent) {
    String action = intent.getAction();
    if (ACTION_REFRESH.equals(action) || Intent.ACTION_DATE_CHANGED.equals(action)
        || Intent.ACTION_TIME_CHANGED.equals(action) || Intent.ACTION_TIMEZONE_CHANGED.equals(action)) {
      AppWidgetManager manager = AppWidgetManager.getInstance(context);
      onUpdate(context, manager,
          manager.getAppWidgetIds(new ComponentName(context, TodayWidget.class)));
    } else {
      super.onReceive(context, intent);
    }
  }

  @Override
  public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
    if (ids.length == 0) return;
    Context app = context.getApplicationContext();
    PendingResult pending = goAsync();
    updates.execute(() -> {
      try (Store store = new Store(app)) {
        manager.updateAppWidget(ids, snapshot(app, store, System.currentTimeMillis()));
      } catch (RuntimeException e) {
        Log.w("TodayWidget", "Could not read today's notes", e);
      } finally {
        pending.finish();
      }
    });
  }

  static RemoteViews snapshot(Context context, Store store, long now) {
    RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_today);
    PendingIntent today = open(context, ACTION_TODAY, 1, 0);
    views.setOnClickPendingIntent(R.id.widget_title, today);
    views.setOnClickPendingIntent(R.id.widget_steps, today);
    views.setOnClickPendingIntent(R.id.widget_add,
        open(context, "app.fastnotes.action.NEW_NOTE", 2, 0));

    ZoneId zone = ZoneId.systemDefault();
    Store.UpcomingReminder reminder = store.nextWidgetReminder(now, zone);
    if (reminder == null) {
      views.setTextViewText(R.id.widget_reminder, context.getString(R.string.widget_no_reminders));
      views.setOnClickPendingIntent(R.id.widget_reminder, today);
    } else {
      int flags = DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_SHOW_DATE
          | DateUtils.FORMAT_ABBREV_MONTH | DateUtils.FORMAT_NO_YEAR;
      views.setTextViewText(R.id.widget_reminder, context.getString(R.string.widget_reminder,
          DateUtils.formatDateTime(context, reminder.time(), flags), reminder.title()));
      views.setOnClickPendingIntent(R.id.widget_reminder,
          open(context, null, 3, reminder.id()));
    }

    long[] day = DayDigest.bounds(now, zone);
    List<PlanTree.Node> steps = store.dayPlanSources(day[0], day[1], true).stream()
        .flatMap(source -> source.steps.stream())
        .filter(step -> !step.done)
        .sorted(Comparator.comparingLong(step -> step.at))
        .limit(2)
        .collect(java.util.stream.Collectors.toList());
    int[] rows = {R.id.widget_step_one, R.id.widget_step_two};
    views.setViewVisibility(R.id.widget_no_steps, steps.isEmpty() ? View.VISIBLE : View.GONE);
    for (int i = 0; i < rows.length; i++) {
      views.setViewVisibility(rows[i], i < steps.size() ? View.VISIBLE : View.GONE);
      if (i < steps.size())
        views.setTextViewText(rows[i], context.getString(R.string.widget_step, steps.get(i).text));
    }
    return views;
  }

  private static PendingIntent open(Context context, String action, int request, long note) {
    Intent intent = new Intent(context, MainActivity.class).setAction(action)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    if (note != 0) intent.putExtra("note", note);
    return PendingIntent.getActivity(context, request, intent,
        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }
}
