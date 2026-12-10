package app.fastnotes;

import android.Manifest;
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
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.time.LocalDate;
import java.time.ZoneId;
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
  private TextView capture;
  private TextView send, microphone, keyboard, prompt, source;
  private LinearLayout welcome;
  private FrameLayout inputModes;
  private AssistantArt orb, waveform;
  private SpeechRecognizer recognizer;
  private boolean listening, dictateNote, requestingMicrophone, textMode, canCapture;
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

    LinearLayout overlay = column();
    overlay.setGravity(Gravity.BOTTOM);
    root.addView(overlay, placement);
    source = text("", 12, green);
    source.setBackground(ripple(field, 28, line));
    source.setPadding(dp(13), dp(5), dp(13), dp(5));
    source.setCompoundDrawablesRelativeWithIntrinsicBounds(
        new AssistantArt.Icon("bolt", green, dp(15)), null, null, null);
    source.setCompoundDrawablePadding(dp(5));
    LinearLayout.LayoutParams sourceParams = new LinearLayout.LayoutParams(-2, -2);
    sourceParams.gravity = Gravity.END;
    sourceParams.setMarginEnd(dp(16));
    sourceParams.bottomMargin = dp(10);
    overlay.addView(source, sourceParams);
    panel = new LinearLayout(context);
    panel.setOrientation(LinearLayout.VERTICAL);
    panel.setPadding(dp(16), dp(8), dp(16), dp(10));
    GradientDrawable sheet = rounded(surface, 0);
    float corner = dp(27);
    sheet.setCornerRadii(new float[] {corner, corner, corner, corner, 0, 0, 0, 0});
    panel.setBackground(sheet);
    panel.setClickable(true);
    panel.setFocusableInTouchMode(true);
    overlay.addView(panel, new LinearLayout.LayoutParams(-1, -2));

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
    heading.addView(iconButton("Закрыть", "close", surface, green, host::close),
        new LinearLayout.LayoutParams(dp(48), dp(48)));
    panel.addView(heading);

    ScrollView contentScroll = new ScrollView(context);
    contentScroll.setVerticalScrollBarEnabled(false);
    LinearLayout content = column();
    contentScroll.addView(content);
    panel.addView(contentScroll, new LinearLayout.LayoutParams(-1, -2, 1));
    welcome = column();
    prompt = text("Что сделать?", 17, green);
    prompt.setGravity(Gravity.CENTER);
    prompt.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    welcome.addView(prompt, new LinearLayout.LayoutParams(-1, -2));
    TextView hint = text("Нажмите микрофон или откройте клавиатуру", 13, muted);
    hint.setGravity(Gravity.CENTER);
    welcome.addView(hint, new LinearLayout.LayoutParams(-1, -2));
    orb = new AssistantArt(context, false, green);
    welcome.addView(orb, new LinearLayout.LayoutParams(-1, dp(137)));
    addAction(welcome, "Создать заметку", "note", () -> openNote(input.getText().toString(), false));
    addAction(welcome, "Напомнить завтра в 09:00", "clock",
        () -> openNote(input.getText().toString(), true));
    addAction(welcome, "Надиктовать заметку", "mic", () -> requestSpeech(true));
    addAction(welcome, "Настройки вызова ассистента", "settings", this::showSettings);
    content.addView(welcome);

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
    capture = action("Скриншот", "image", field, green, this::toggleCapture);
    content.addView(capture, new LinearLayout.LayoutParams(-2, -2));

    LinearLayout composer = row();
    composer.setPadding(0, dp(8), 0, 0);
    keyboard = iconButton("Клавиатура", "keyboard", surface, green, this::showKeyboard);
    composer.addView(keyboard, new LinearLayout.LayoutParams(dp(48), dp(48)));
    inputModes = new FrameLayout(context);
    inputModes.setBackground(ripple(field, 28, line));
    composer.addView(inputModes, new LinearLayout.LayoutParams(0, -2, 1));
    LinearLayout voice = row();
    voice.setPadding(dp(10), 0, dp(3), 0);
    waveform = new AssistantArt(context, true, green);
    voice.addView(waveform, new LinearLayout.LayoutParams(0, dp(48), 1));
    microphone = iconButton("Микрофон", "mic", 0xff245541, Color.WHITE,
        () -> requestSpeech(false));
    voice.addView(microphone, new LinearLayout.LayoutParams(dp(44), dp(44)));
    inputModes.addView(voice, new FrameLayout.LayoutParams(-1, -2));
    composer.addView(iconButton("Настройки ассистента", "settings", surface, green, this::showSettings),
        new LinearLayout.LayoutParams(dp(48), dp(48)));
    panel.addView(composer);

    input = new EditText(context);
    input.setHint("Напишите вопрос…");
    input.setTextColor(ink);
    input.setHintTextColor(muted);
    input.setTextSize(16);
    input.setMaxLines(4);
    input.setMinHeight(dp(48));
    input.setPadding(dp(14), dp(6), dp(14), dp(6));
    input.setBackgroundColor(Color.TRANSPARENT);
    input.setFilters(new InputFilter[] {new InputFilter.LengthFilter(MainActivity.CHAT_INPUT_LIMIT)});
    input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
        | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
    input.addTextChangedListener(new TextWatcher() {
      @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
      @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
      @Override public void afterTextChanged(Editable text) { refresh(); }
    });
    inputModes.addView(input, new FrameLayout.LayoutParams(-1, -2));
    send = action("Отправить", "send", 0xff245541, Color.WHITE, null);
    send.setOnClickListener(v -> {
      if (pending == null) {
        submit();
        return;
      }
      if (needsConsent)
        context.getSharedPreferences("settings", 0).edit().putBoolean("consent", true).apply();
      requestAnswer(invocation, pending);
    });
    LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(-2, -2);
    sendParams.gravity = Gravity.END;
    sendParams.topMargin = dp(6);
    panel.addView(send, sendParams);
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

  void show(String origin, boolean expectsScreenshot) {
    invocation++;
    shown = true;
    reset();
    panel.requestFocus();
    input.setText("");
    canCapture = expectsScreenshot;
    source.setText(origin);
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
    stopSpeech();
    requestingMicrophone = false;
    textMode = false;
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
    welcome.setVisibility(messages.getChildCount() == 0 && !textMode ? View.VISIBLE : View.GONE);
    input.setVisibility(textMode ? View.VISIBLE : View.GONE);
    inputModes.getChildAt(0).setVisibility(textMode ? View.GONE : View.VISIBLE);
    keyboard.setContentDescription(textMode ? "Голосовой ввод" : "Клавиатура");
    capture.setVisibility(canCapture && (textMode || attached) ? View.VISIBLE : View.GONE);
    capture.setEnabled(!saving && pending == null && screenshot != null);
    capture.setText(attached ? "Убрать снимок" : "Скриншот");
    preview.setVisibility(attached ? View.VISIBLE : View.GONE);
    status.setVisibility(status.length() == 0 ? View.GONE : View.VISIBLE);
    captureStatus.setVisibility(captureStatus.length() == 0 || !textMode ? View.GONE : View.VISIBLE);
    send.setText(pending == null ? "Отправить" : needsConsent ? "Разрешить и отправить" : "Повторить");
    send.setVisibility(textMode || pending != null ? View.VISIBLE : View.GONE);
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
    if (!text.isEmpty()) {
      TextView body = text(text, 15, ink);
      body.setTextIsSelectable(true);
      bubble.addView(body);
    }
    if (hasDraft) {
      TextView draft = text("Предложение можно открыть в истории чатов.", 14, green);
      bubble.addView(draft);
    }
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
    params.gravity = user ? Gravity.END : Gravity.START;
    params.topMargin = dp(4);
    params.bottomMargin = dp(4);
    if (image != null) params.width = dp(160);
    messages.addView(bubble, params);
    scrollToLatest();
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

  private void showKeyboard() {
    stopSpeech();
    textMode = !textMode;
    refresh();
    if (!textMode) {
      context.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(input.getWindowToken(), 0);
      panel.requestFocus();
      return;
    }
    input.requestFocus();
    input.post(() -> {
      if (shown && input.hasFocus())
        context.getSystemService(InputMethodManager.class).showSoftInput(input, 0);
    });
  }

  private void showSettings() {
    if (AssistantShortcutActivity.openAssistantSettings(context)) {
      host.close();
    } else {
      status.setText("Настройки системного ассистента недоступны на этом устройстве");
      refresh();
    }
  }

  private void openNote(String body, boolean tomorrow) {
    long reminder = tomorrow
        ? LocalDate.now().plusDays(1).atTime(9, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        : 0;
    Intent note = new Intent(context, MainActivity.class)
        .setAction(MainActivity.ACTION_ASSISTANT_NOTE)
        .putExtra(Intent.EXTRA_TEXT, body)
        .putExtra(MainActivity.EXTRA_ASSISTANT_REMINDER, reminder)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    context.startActivity(note);
    host.close();
  }

  private void requestSpeech(boolean forNote) {
    if (listening) {
      if (recognizer != null) recognizer.stopListening();
      return;
    }
    if (requestingMicrophone || saving) return;
    dictateNote = forNote;
    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      requestingMicrophone = true;
      host.requestMicrophone();
      return;
    }
    startSpeech(false, "");
  }

  void listenAfterButton() {
    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
      return;
    int current = invocation;
    panel.post(() -> {
      if (isCurrent(current) && !textMode && !listening) requestSpeech(false);
    });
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
        @Override public void onRmsChanged(float rms) {
          if (recognizer == current) waveform.level(rms);
        }

        @Override public void onResults(Bundle result) {
          if (recognizer != current) return;
          var alternatives = result.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
          String words = alternatives == null || alternatives.isEmpty() ? "" : alternatives.get(0);
          stopSpeech();
          if (words == null || words.trim().isEmpty()) {
            speechError("Речь не распознана. Попробуйте ещё раз.");
          } else if (dictateNote) {
            openNote(words, false);
          } else {
            textMode = true;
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
      prompt.setText("Слушаю… Что сделать?");
      microphone.setContentDescription("Закончить голосовой ввод");
      orb.active(true);
      waveform.active(true);
      status.setText("");
      refresh();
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
    listening = false;
    if (prompt == null) return;
    prompt.setText("Что сделать?");
    microphone.setContentDescription("Микрофон");
    orb.active(false);
    waveform.active(false);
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

  private void addAction(LinearLayout parent, String label, String icon, Runnable click) {
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
    params.topMargin = dp(6);
    parent.addView(action(label, icon, lime, green, click), params);
  }

  private TextView action(String label, String icon, int fill, int iconColor, Runnable click) {
    TextView button = text(label, 15, iconColor == Color.WHITE ? Color.WHITE : ink);
    button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    button.setMinHeight(dp(44));
    button.setPaddingRelative(dp(12), dp(5), dp(12), dp(5));
    button.setCompoundDrawablesRelativeWithIntrinsicBounds(
        new AssistantArt.Icon(icon, iconColor, dp(20)), null, null, null);
    button.setCompoundDrawablePadding(dp(9));
    button.setBackground(ripple(fill, 13, 0));
    button.setFocusable(true);
    if (click != null) button.setOnClickListener(v -> click.run());
    return button;
  }

  private TextView iconButton(String description, String icon, int fill, int color, Runnable click) {
    TextView button = text("", 15, color);
    button.setGravity(Gravity.CENTER);
    button.setCompoundDrawablesWithIntrinsicBounds(null,
        new AssistantArt.Icon(icon, color, dp(22)), null, null);
    button.setPadding(0, dp(11), 0, 0);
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
