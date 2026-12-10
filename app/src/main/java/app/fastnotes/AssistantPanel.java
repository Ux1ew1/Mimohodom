package app.fastnotes;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.core.view.OneShotPreDrawListener;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

final class AssistantPanel {
  private static final ExecutorService IO = Executors.newSingleThreadExecutor();

  interface Host {
    void close();
    void requestMicrophone();
  }

  private final Context context;
  private final Host host;
  private final int ink, green, muted, lime, surface, line, field, bubble;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private LinearLayout panel;
  private LinearLayout messages;
  private ScrollView conversation;
  private EditText input;
  private ImageView preview;
  private ImageButton capture, send, microphone;
  private TextView retry;
  private ValueAnimator typing;
  private SpeechRecognizer recognizer;
  private boolean listening, requestingMicrophone, canCapture;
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
    if (shown && screenshot == null) {
      captureStatus.setText("Снимок экрана недоступен");
      refresh();
    }
  };

  AssistantPanel(Context context, Host host) {
    this.context = context;
    this.host = host;
    String theme = context.getSharedPreferences("settings", 0).getString("theme", "auto");
    boolean dark = "dark".equals(theme) || ("auto".equals(theme)
        && (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES);
    ink = dark ? 0xffe8f2e9 : 0xff1e3028;
    green = dark ? 0xffa4deba : 0xff245541;
    muted = dark ? 0xffaec0b3 : 0xff596960;
    lime = dark ? 0xff32463a : 0xffe9f1d8;
    surface = dark ? 0xff1b2821 : 0xfffcfdf9;
    line = dark ? 0xff506658 : 0xffd5e0d3;
    field = dark ? 0xff25352b : 0xfff1f5ed;
    bubble = dark ? 0xff283a30 : 0xffedf2eb;
  }

  View createView(Window window, boolean launcher) {
    if (window != null) {
      if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false);
      window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
          | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
      window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    FrameLayout root = new FrameLayout(context);
    if (launcher) root.setBackgroundColor(0x48213229);
    root.setOnClickListener(v -> host.close());
    FrameLayout.LayoutParams placement =
        new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
    placement.topMargin = dp(8);

    panel = column();
    panel.setPadding(dp(16), dp(8), dp(16), dp(10));
    GradientDrawable sheet = rounded(surface, 0);
    float corner = dp(27);
    sheet.setCornerRadii(new float[] {corner, corner, corner, corner, 0, 0, 0, 0});
    panel.setBackground(sheet);
    panel.setClickable(true);
    panel.setFocusableInTouchMode(true);
    root.addView(panel, placement);

    View grip = new View(context);
    grip.setBackground(rounded(line, 4));
    LinearLayout.LayoutParams gripParams = new LinearLayout.LayoutParams(dp(32), dp(4));
    gripParams.gravity = Gravity.CENTER_HORIZONTAL;
    panel.addView(grip, gripParams);

    LinearLayout heading = row();
    heading.setPadding(dp(7), dp(1), 0, 0);
    TextView title = text("Ассистент", 25, ink);
    title.setTypeface(Typeface.create("serif", Typeface.NORMAL));
    heading.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
    capture = iconButton("Прикрепить снимок экрана", "image", surface, green, this::toggleCapture);
    heading.addView(capture, new LinearLayout.LayoutParams(dp(48), dp(48)));
    heading.addView(iconButton("Закрыть", "close", surface, green, host::close),
        new LinearLayout.LayoutParams(dp(48), dp(48)));
    panel.addView(heading);

    ScrollView contentScroll = new ScrollView(context);
    contentScroll.setVerticalScrollBarEnabled(false);
    LinearLayout content = column();
    contentScroll.addView(content);
    panel.addView(contentScroll, new LinearLayout.LayoutParams(-1, -2, 1));
    messages = column();
    conversation = contentScroll;
    content.addView(messages);

    preview = new ImageView(context);
    preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
    preview.setContentDescription("Снимок экрана на момент вызова");
    preview.setVisibility(View.GONE);
    content.addView(preview, new LinearLayout.LayoutParams(-1, dp(100)));

    captureStatus = text("", 13, muted);
    content.addView(captureStatus);
    status = text("", 13, green);
    status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    content.addView(status);
    retry = text("", 15, green);
    retry.setGravity(Gravity.CENTER);
    retry.setMinHeight(dp(48));
    retry.setPadding(dp(12), dp(4), dp(12), dp(4));
    retry.setBackground(ripple(lime, 14, 0));
    retry.setFocusable(true);
    retry.setOnClickListener(v -> retryAnswer());
    content.addView(retry, new LinearLayout.LayoutParams(-2, -2));

    LinearLayout composer = row();
    composer.setPadding(0, dp(8), 0, 0);
    panel.addView(composer);

    input = new EditText(context);
    input.setHint("Напишите вопрос…");
    input.setTextColor(ink);
    input.setHintTextColor(muted);
    input.setTextSize(16);
    input.setMaxLines(4);
    input.setMinHeight(dp(48));
    input.setPadding(dp(14), dp(6), dp(14), dp(6));
    input.setBackground(ripple(field, 24, line));
    input.setFilters(new InputFilter[] {new InputFilter.LengthFilter(MainActivity.CHAT_INPUT_LIMIT)});
    input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
        | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
    input.addTextChangedListener(new TextWatcher() {
      @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
      @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
      @Override public void afterTextChanged(Editable text) { refresh(); }
    });
    composer.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
    microphone = iconButton("Микрофон", "mic", field, green, this::requestSpeech);
    addComposerButton(composer, microphone);
    send = iconButton("Отправить", "send", 0xff245541, Color.WHITE, this::submit);
    addComposerButton(composer, send);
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

  void show(boolean expectsScreenshot) {
    invocation++;
    shown = true;
    reset();
    panel.requestFocus();
    input.setText("");
    canCapture = expectsScreenshot;
    captureStatus.setText(expectsScreenshot ? "Подготавливаю снимок…" : "");
    if (expectsScreenshot) ui.postDelayed(captureTimeout, 2000);
    refresh();
  }

  void receiveScreenshot(Bitmap bitmap) {
    if (!shown || saving || attached) return;
    ui.removeCallbacks(captureTimeout);
    screenshot = bitmap;
    captureStatus.setText(bitmap == null ? "Снимок экрана недоступен" : "");
    refresh();
  }

  void hide() {
    shown = false;
    reset();
    if (input != null) input.setText("");
  }

  private void reset() {
    ui.removeCallbacks(captureTimeout);
    if (typing != null) {
      typing.removeAllListeners();
      typing.cancel();
      typing = null;
    }
    stopSpeech();
    requestingMicrophone = false;
    screenshot = null;
    attached = false;
    saving = false;
    answering = false;
    needsConsent = false;
    chat = 0;
    pending = null;
    if (messages != null) {
      messages.removeAllViews();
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
    capture.setVisibility(canCapture ? View.VISIBLE : View.GONE);
    capture.setEnabled(!saving && pending == null && screenshot != null);
    capture.setContentDescription(attached ? "Убрать снимок экрана" : "Прикрепить снимок экрана");
    capture.setSelected(attached);
    preview.setVisibility(attached ? View.VISIBLE : View.GONE);
    status.setVisibility(status.length() == 0 ? View.GONE : View.VISIBLE);
    captureStatus.setVisibility(captureStatus.length() == 0 ? View.GONE : View.VISIBLE);
    retry.setText(needsConsent ? "Разрешить и отправить" : "Повторить");
    retry.setVisibility(pending != null && !saving && !answering ? View.VISIBLE : View.GONE);
    send.setEnabled(!saving && !answering && pending == null
        && (attached || !input.getText().toString().trim().isEmpty()));
    send.setAlpha(send.isEnabled() ? 1f : .5f);
    microphone.setEnabled(!saving && !answering && !requestingMicrophone);
  }

  private void retryAnswer() {
    if (pending == null || saving || answering) return;
    if (needsConsent)
      context.getSharedPreferences("settings", 0).edit().putBoolean("consent", true).apply();
    requestAnswer(invocation, pending);
  }

  private void submit() {
    String text = input.getText().toString().trim();
    Bitmap image = attached ? screenshot : null;
    if (!shown || saving || pending != null || (text.isEmpty() && image == null)) return;
    stopSpeech();
    saving = true;
    status.setText("Сохраняю запрос…");
    refresh();
    int request = invocation;
    long currentChat = chat;
    Context app = context.getApplicationContext();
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
    SystemAssistantRequest.Start start = SystemAssistantRequest.start(context.getApplicationContext(), turn,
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
    IO.execute(() -> readReply(context.getApplicationContext(), request, turn.chat(), delivery.replyId));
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
    if (!user && typing != null) typing.end();
    LinearLayout bubble = new LinearLayout(context);
    bubble.setOrientation(LinearLayout.VERTICAL);
    bubble.setPadding(dp(10), dp(8), dp(10), dp(8));
    bubble.setBackground(rounded(user ? lime : this.bubble, 12));
    if (image != null) {
      ImageView thumbnail = new ImageView(context);
      thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
      thumbnail.setContentDescription("Прикреплённый скриншот");
      thumbnail.setImageBitmap(image);
      bubble.addView(thumbnail, new LinearLayout.LayoutParams(-1, dp(84)));
    }
    TextView body = text(user ? text : "", 15, ink);
    if (!text.isEmpty()) {
      if (user) body.setTextIsSelectable(true);
      bubble.addView(body);
    }
    TextView draft = text("Предложение можно открыть в истории чатов.", 14, green);
    if (hasDraft) {
      if (!user && !text.isEmpty()) draft.setVisibility(View.GONE);
      bubble.addView(draft);
    }
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
    params.gravity = user ? Gravity.END : Gravity.START;
    params.topMargin = dp(4);
    params.bottomMargin = dp(4);
    if (image != null) params.width = dp(160);
    messages.addView(bubble, params);
    scrollToLatest();
    if (!user && !text.isEmpty()) revealReply(body, text, draft);
  }

  private void revealReply(TextView body, String answer, TextView draft) {
    ValueAnimator animator = ReplyTyping.create(answer, part -> {
      if (body.length() != part.length()) {
        followReply();
        body.setText(part);
      }
    });
    animator.addListener(new AnimatorListenerAdapter() {
      @Override public void onAnimationEnd(Animator animation) {
        followReply();
        body.setText(answer);
        body.setOnClickListener(null);
        body.setTextIsSelectable(true);
        draft.setVisibility(View.VISIBLE);
        typing = null;
      }
    });
    body.setOnClickListener(v -> animator.end());
    typing = animator;
    animator.start();
  }

  private void followReply() {
    View content = conversation.getChildAt(0);
    int position = conversation.getScrollY();
    if (!conversation.isAttachedToWindow()
        || content.getHeight() - conversation.getHeight() - position > dp(24)) return;
    OneShotPreDrawListener.add(conversation, () -> {
      if (shown && conversation.getScrollY() == position)
        conversation.scrollTo(0, Math.max(0, content.getHeight() - conversation.getHeight()));
    });
  }

  private void toggleCapture() {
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
  }

  private void requestSpeech() {
    if (listening) {
      if (recognizer != null) recognizer.stopListening();
      return;
    }
    if (requestingMicrophone || saving || answering) return;
    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      requestingMicrophone = true;
      refresh();
      host.requestMicrophone();
      return;
    }
    startSpeech(false, "");
  }

  void microphonePermission(boolean granted) {
    if (!shown || !requestingMicrophone) return;
    requestingMicrophone = false;
    if (granted) startSpeech(false, "");
    else speechError("Для голосового ввода разрешите доступ к микрофону");
  }

  private void startSpeech(boolean systemOnly, String fallbackMessage) {
    try {
      SpeechRecognizer local = systemOnly ? null : AssistantSpeech.onDevice(context);
      recognizer = local != null ? local : AssistantSpeech.system(context);
      if (recognizer == null) {
        speechError(fallbackMessage.isEmpty()
            ? "На устройстве недоступно распознавание речи" : fallbackMessage);
        return;
      }
      SpeechRecognizer current = recognizer;
      current.setRecognitionListener(new AssistantSpeech.Listener() {
        @Override public void onResults(Bundle result) {
          if (recognizer != current) return;
          var alternatives = result.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
          String words = alternatives == null || alternatives.isEmpty() ? "" : alternatives.get(0);
          stopSpeech();
          if (words == null || words.trim().isEmpty()) {
            speechError("Речь не распознана. Попробуйте ещё раз.");
          } else {
            if (input.length() > 0) input.append(" ");
            input.append(words);
            input.setSelection(input.length());
            refresh();
          }
        }

        @Override public void onError(int error) {
          if (recognizer != current) return;
          String message = AssistantSpeech.errorMessage(error);
          if (local != null && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
              || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)) {
            stopSpeech();
            startSpeech(true, message);
          } else {
            speechError(message);
          }
        }
      });
      listening = true;
      microphone.setContentDescription("Закончить голосовой ввод");
      status.setText("Слушаю…");
      refresh();
      scrollToLatest();
      current.startListening(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
          .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
          .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU"));
    } catch (RuntimeException error) {
      Log.w("FastNotes", "Could not start assistant speech recognition", error);
      speechError("Не удалось запустить распознавание речи");
    }
  }

  private void speechError(String message) {
    stopSpeech();
    status.setText(message);
    refresh();
    scrollToLatest();
  }

  private void scrollToLatest() {
    conversation.post(() -> conversation.scrollTo(0, conversation.getChildAt(0).getHeight()));
  }

  void suspendSpeech() {
    stopSpeech();
  }

  private void stopSpeech() {
    SpeechRecognizer current = recognizer;
    recognizer = null;
    if (current != null) current.destroy();
    if (listening) status.setText("");
    listening = false;
    if (microphone != null) microphone.setContentDescription("Микрофон");
  }

  private LinearLayout column() {
    LinearLayout column = new LinearLayout(context);
    column.setOrientation(LinearLayout.VERTICAL);
    return column;
  }

  private LinearLayout row() {
    LinearLayout row = new LinearLayout(context);
    row.setGravity(Gravity.CENTER_VERTICAL);
    return row;
  }

  private TextView text(String value, int size, int color) {
    TextView text = new TextView(context);
    text.setText(value);
    text.setTextSize(size);
    text.setTextColor(color);
    return text;
  }

  private void addComposerButton(LinearLayout composer, ImageButton button) {
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(48), dp(48));
    params.setMarginStart(dp(6));
    composer.addView(button, params);
  }

  private ImageButton iconButton(String description, String icon, int fill, int color, Runnable click) {
    ImageButton button = new ImageButton(context);
    button.setScaleType(ImageView.ScaleType.CENTER);
    button.setImageDrawable(new AssistantIcon(icon, color, dp(22)));
    button.setBackground(ripple(fill, 26, 0));
    button.setContentDescription(description);
    button.setFocusable(true);
    button.setOnClickListener(v -> click.run());
    return button;
  }

  private RippleDrawable ripple(int fill, int radius, int stroke) {
    GradientDrawable background = rounded(fill, radius);
    if (stroke != 0) background.setStroke(dp(1), stroke);
    return new RippleDrawable(ColorStateList.valueOf(0x2828634b), background, null);
  }

  private GradientDrawable rounded(int fill, int radius) {
    GradientDrawable background = new GradientDrawable();
    background.setColor(fill);
    background.setCornerRadius(dp(radius));
    return background;
  }

  private int dp(int value) {
    return Math.round(value * context.getResources().getDisplayMetrics().density);
  }
}
