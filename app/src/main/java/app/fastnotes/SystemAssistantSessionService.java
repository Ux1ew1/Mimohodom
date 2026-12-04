package app.fastnotes;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

public final class SystemAssistantSessionService extends VoiceInteractionSessionService {
  private static final ExecutorService IO = Executors.newSingleThreadExecutor();

  @Override
  public VoiceInteractionSession onNewSession(Bundle args) {
    return new AssistantPanel(this);
  }

  private static final class AssistantPanel extends VoiceInteractionSession {
    private static final int INK = 0xff1e3028;
    private static final int GREEN = 0xff315f49;
    private static final int LIME = 0xffe6efcc;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout panel;
    private LinearLayout messages;
    private ScrollView conversation;
    private EditText input;
    private ImageView preview;
    private Button capture;
    private Button send;
    private TextView status;
    private TextView captureStatus;
    private Bitmap screenshot;
    private boolean shown;
    private boolean attached;
    private boolean saving;
    private boolean answering;
    private boolean needsConsent;
    private long chat;
    private SystemAssistantRequest.Turn pending;
    private int invocation;
    private final Runnable captureTimeout = () -> {
      if (shown && screenshot == null) captureStatus.setText("Снимок экрана недоступен");
    };

    AssistantPanel(Context context) {
      super(context);
    }

    @Override
    public View onCreateContentView() {
      Context context = getContext();
      Window window = getWindow().getWindow();
      if (window != null) {
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
      }
      FrameLayout root = new FrameLayout(context);
      root.setOnClickListener(v -> hide());
      FrameLayout.LayoutParams placement =
          new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
      placement.setMargins(dp(12), dp(12), dp(12), dp(12));

      panel = new LinearLayout(context);
      panel.setOrientation(LinearLayout.VERTICAL);
      panel.setPadding(dp(16), dp(8), dp(16), dp(12));
      panel.setBackground(rounded(0xffffffff, 20));
      panel.setClickable(true);
      panel.setFocusableInTouchMode(true);
      root.addView(panel, placement);

      LinearLayout heading = new LinearLayout(context);
      heading.setGravity(Gravity.CENTER_VERTICAL);
      TextView title = new TextView(context);
      title.setText(R.string.system_assistant_title);
      title.setTextColor(INK);
      title.setTextSize(20);
      title.setTypeface(Typeface.create("serif", Typeface.NORMAL));
      heading.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
      Button close = button("×", LIME);
      close.setContentDescription("Закрыть");
      close.setOnClickListener(v -> hide());
      heading.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
      panel.addView(heading);

      messages = new LinearLayout(context);
      messages.setOrientation(LinearLayout.VERTICAL);
      conversation = new ScrollView(context) {
        @Override
        protected void onMeasure(int width, int height) {
          int cap = Math.min(dp(220), View.MeasureSpec.getSize(height) / 2);
          super.onMeasure(width, View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST));
        }
      };
      conversation.setVisibility(View.GONE);
      conversation.addView(messages);
      panel.addView(conversation, new LinearLayout.LayoutParams(-1, -2));

      input = new EditText(context);
      input.setHint("Напишите вопрос…");
      input.setTextColor(INK);
      input.setTextSize(16);
      input.setMaxLines(4);
      input.setFilters(new InputFilter[] {new InputFilter.LengthFilter(MainActivity.CHAT_INPUT_LIMIT)});
      input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
          | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
          | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
      input.addTextChangedListener(new TextWatcher() {
        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
        @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
        @Override public void afterTextChanged(Editable text) { refresh(); }
      });
      panel.addView(input, new LinearLayout.LayoutParams(-1, -2));

      preview = new ImageView(context);
      preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
      preview.setContentDescription("Снимок экрана на момент вызова");
      preview.setVisibility(View.GONE);
      panel.addView(preview, new LinearLayout.LayoutParams(-1, dp(100)));

      captureStatus = new TextView(context);
      captureStatus.setTextColor(GREEN);
      captureStatus.setTextSize(13);
      panel.addView(captureStatus);

      status = new TextView(context);
      status.setTextColor(GREEN);
      status.setTextSize(13);
      status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
      panel.addView(status);

      LinearLayout actions = new LinearLayout(context);
      capture = button("Скриншот", LIME);
      capture.setOnClickListener(v -> {
        attached = !attached;
        if (attached) {
          preview.setImageBitmap(screenshot);
          captureStatus.setText(LocalLlm.enabled(context)
              ? "Для отправки снимка выберите Polza.AI в настройках"
              : "Снимок будет отправлен в Polza.AI вместе с запросом");
        } else {
          preview.setImageDrawable(null);
          captureStatus.setText("");
        }
        refresh();
      });
      actions.addView(capture, new LinearLayout.LayoutParams(0, -2, 1));
      send = button("Отправить", GREEN);
      send.setTextColor(0xffffffff);
      send.setOnClickListener(v -> {
        if (pending == null) {
          submit();
          return;
        }
        if (needsConsent)
          getContext().getSharedPreferences("settings", 0).edit().putBoolean("consent", true).apply();
        requestAnswer(invocation, pending);
      });
      LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(0, -2, 1);
      sendParams.setMarginStart(dp(8));
      actions.addView(send, sendParams);
      panel.addView(actions);
      root.setOnApplyWindowInsetsListener((v, insets) -> {
        if (Build.VERSION.SDK_INT >= 30) {
          android.graphics.Insets padding = insets.getInsets(
              WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
          v.setPadding(padding.left, padding.top, padding.right, padding.bottom);
        } else {
          v.setPadding(insets.getStableInsetLeft(), insets.getStableInsetTop(),
              insets.getStableInsetRight(),
              Math.max(insets.getStableInsetBottom(), insets.getSystemWindowInsetBottom()));
        }
        return insets;
      });
      return root;
    }

    @Override
    public void onShow(Bundle args, int showFlags) {
      super.onShow(args, showFlags);
      invocation++;
      shown = true;
      reset();
      panel.requestFocus();
      input.setText("");
      boolean expectsScreenshot = (showFlags & SHOW_WITH_SCREENSHOT) != 0;
      captureStatus.setText(expectsScreenshot ? "Подготавливаю снимок…" : "Снимок экрана недоступен");
      if (expectsScreenshot) ui.postDelayed(captureTimeout, 2000);
      refresh();
    }

    @Override
    public void onHandleScreenshot(Bitmap bitmap) {
      if (!shown || saving || attached) return;
      ui.removeCallbacks(captureTimeout);
      screenshot = bitmap;
      captureStatus.setText(bitmap == null ? "Снимок экрана недоступен" : "");
      refresh();
    }

    @Override
    public void onHide() {
      shown = false;
      reset();
      if (input != null) input.setText("");
      super.onHide();
    }

    @Override
    public void onDestroy() {
      shown = false;
      reset();
      super.onDestroy();
    }

    private void reset() {
      ui.removeCallbacks(captureTimeout);
      screenshot = null;
      attached = false;
      saving = false;
      answering = false;
      needsConsent = false;
      chat = 0;
      pending = null;
      if (messages != null) {
        messages.removeAllViews();
        conversation.setVisibility(View.GONE);
        status.setText("");
        captureStatus.setText("");
      }
      if (preview != null) {
        preview.setImageDrawable(null);
        preview.setVisibility(View.GONE);
      }
    }

    private void refresh() {
      if (send == null) return;
      input.setEnabled(!saving);
      capture.setEnabled(!saving && pending == null && screenshot != null);
      capture.setText(attached ? "Убрать снимок" : "Скриншот");
      preview.setVisibility(attached ? View.VISIBLE : View.GONE);
      status.setVisibility(status.length() == 0 ? View.GONE : View.VISIBLE);
      captureStatus.setVisibility(captureStatus.length() == 0 ? View.GONE : View.VISIBLE);
      send.setText(pending == null ? "Отправить" : needsConsent ? "Разрешить и отправить" : "Повторить");
      send.setEnabled(!saving && !answering
          && (pending != null || attached || !input.getText().toString().trim().isEmpty()));
    }

    private void submit() {
      String text = input.getText().toString().trim();
      Bitmap image = attached ? screenshot : null;
      if (!shown || saving || pending != null || (text.isEmpty() && image == null)) return;
      saving = true;
      status.setText("Сохраняю запрос…");
      refresh();
      int request = invocation;
      long currentChat = chat;
      Context app = getContext().getApplicationContext();
      IO.execute(() -> {
        try {
          SystemAssistantRequest.Turn turn = SystemAssistantRequest.save(app, currentChat, text, image);
          ui.post(() -> {
            if (isCurrent(request)) {
              chat = turn.chat();
              pending = turn;
              saving = false;
              attached = false;
              if (image != null) {
                screenshot = null;
                preview.setImageDrawable(null);
                captureStatus.setText("");
              }
              input.setText("");
              addMessage(true, text, image, false);
            }
            requestAnswer(request, turn);
          });
        } catch (Exception | OutOfMemoryError error) {
          Log.e("FastNotes", "Could not save assistant request", error);
          ui.post(() -> {
            if (!isCurrent(request)) return;
            saving = false;
            status.setText("Не удалось сохранить запрос. Попробуйте ещё раз.");
            refresh();
          });
        }
      });
    }

    private boolean isCurrent(int request) {
      return shown && request == invocation;
    }

    private void requestAnswer(int request, SystemAssistantRequest.Turn turn) {
      if (isCurrent(request) && answering) return;
      Context context = getContext().getApplicationContext();
      SystemAssistantRequest.Start start = SystemAssistantRequest.start(context, turn,
          delivery -> answerFinished(request, turn, delivery));
      if (!isCurrent(request)) return;
      answering = start.delivery() != null;
      needsConsent = start.needsConsent();
      status.setText(answering ? "Ожидаем ответ…" : start.message());
      refresh();
    }

    private void answerFinished(int request, SystemAssistantRequest.Turn turn,
        ChatRunner.Delivery delivery) {
      if (!isCurrent(request)) return;
      if (delivery.replyId == 0) {
        answering = false;
        status.setText(delivery.failure.isEmpty() ? "Не удалось получить ответ." : delivery.failure);
        refresh();
        return;
      }
      Context context = getContext().getApplicationContext();
      IO.execute(() -> readReply(context, request, turn.chat(), delivery.replyId));
    }

    private void readReply(Context context, int request, long chatId, long replyId) {
      JSONObject reply = null;
      try {
        try (Store store = new Store(context)) {
          JSONArray history = store.messages(chatId);
          for (int i = history.length() - 1; i >= 0; i--) {
            JSONObject message = history.getJSONObject(i);
            if (message.optLong("id") == replyId) {
              reply = message;
              break;
            }
          }
        }
      } catch (Exception error) {
        Log.e("FastNotes", "Could not read assistant reply", error);
      }
      JSONObject result = reply;
      ui.post(() -> {
        if (!isCurrent(request)) return;
        pending = null;
        answering = false;
        if (result == null) {
          status.setText("Не удалось показать ответ. Переписка сохранена в истории чатов.");
        } else {
          status.setText("");
          addMessage(false, ChatMemo.split(result.optString("content")).text, null,
              !result.optString("draft").isEmpty());
        }
        refresh();
      });
    }

    private void addMessage(boolean user, String text, Bitmap image, boolean hasDraft) {
      LinearLayout bubble = new LinearLayout(getContext());
      bubble.setOrientation(LinearLayout.VERTICAL);
      bubble.setPadding(dp(10), dp(8), dp(10), dp(8));
      bubble.setBackground(rounded(user ? LIME : 0xfff1f3ef, 12));
      if (image != null) {
        ImageView thumbnail = new ImageView(getContext());
        thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
        thumbnail.setContentDescription("Прикреплённый скриншот");
        thumbnail.setImageBitmap(image);
        bubble.addView(thumbnail, new LinearLayout.LayoutParams(-1, dp(84)));
      }
      if (!text.isEmpty()) {
        TextView body = new TextView(getContext());
        body.setTextColor(INK);
        body.setTextSize(15);
        body.setTextIsSelectable(true);
        body.setText(text);
        bubble.addView(body);
      }
      if (hasDraft) {
        TextView draft = new TextView(getContext());
        draft.setTextColor(GREEN);
        draft.setText("Предложение можно открыть в истории чатов.");
        bubble.addView(draft);
      }
      LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
      params.gravity = user ? Gravity.END : Gravity.START;
      params.topMargin = dp(4);
      params.bottomMargin = dp(4);
      if (image != null) params.width = dp(160);
      messages.addView(bubble, params);
      conversation.setVisibility(View.VISIBLE);
      conversation.post(() -> conversation.scrollTo(0, messages.getHeight()));
    }

    private Button button(String text, int color) {
      Button button = new Button(getContext());
      button.setAllCaps(false);
      button.setText(text);
      button.setTextColor(INK);
      button.setTextSize(14);
      button.setMinHeight(dp(48));
      button.setBackgroundTintList(new ColorStateList(
          new int[][] {new int[] {-android.R.attr.state_enabled}, new int[0]},
          new int[] {0xffa4aaa2, color}));
      return button;
    }

    private GradientDrawable rounded(int fill, int radius) {
      GradientDrawable background = new GradientDrawable();
      background.setColor(fill);
      background.setCornerRadius(dp(radius));
      return background;
    }

    private int dp(int value) {
      return Math.round(value * getContext().getResources().getDisplayMetrics().density);
    }
  }
}
