package com.max2idea.android.limbo.vnc;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full screen in-app display for the loopback QEMU VNC server.
 * Start it after the VM has been started; it retries until the server is up.
 */
public class VncDisplayActivity extends Activity implements RfbClient.Listener {

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 5900;

    private VncView view;
    private TextView status;
    private EditText input;
    private LinearLayout inputBar;
    private Button rightButton;

    private RfbClient client;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean framePending = new AtomicBoolean(false);

    private boolean everConnected;
    private boolean destroyed;
    private boolean retryScheduled;
    private int retries;
    private boolean rightArmed;
    private String lastText = "";
    private boolean suppressText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        enterImmersive();
        buildUi();
        connect();
    }

    private void enterImmersive() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enterImmersive();
        }
    }

    private Button button(String text, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(20, 6, 20, 6);
        button.setOnClickListener(listener);
        return button;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        view = new VncView(this);
        view.setInputListener(new VncView.InputListener() {
            @Override
            public void onPointer(int mask, int x, int y) {
                if (client != null) {
                    client.sendPointer(mask, x, y);
                }
            }

            @Override
            public void onGestureEnd() {
                if (rightArmed) {
                    rightArmed = false;
                    updateRightButton();
                }
            }
        });
        root.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        status = new TextView(this);
        status.setText("正在等待虚拟机启动…");
        status.setTextColor(Color.WHITE);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        status.setGravity(Gravity.CENTER);
        status.setPadding(32, 24, 32, 24);
        status.setShadowLayer(4, 0, 0, Color.BLACK);
        root.addView(status, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.VERTICAL);
        tools.setAlpha(0.9f);
        tools.addView(button("键盘", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleKeyboard();
            }
        }));
        rightButton = button("右键:关", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                rightArmed = !rightArmed;
                updateRightButton();
            }
        });
        tools.addView(rightButton);
        tools.addView(button("Ctrl+Alt+Del", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendCtrlAltDel();
            }
        }));
        tools.addView(button("关闭", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        }));
        FrameLayout.LayoutParams toolParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        toolParams.topMargin = 32;
        toolParams.rightMargin = 16;
        root.addView(tools, toolParams);

        inputBar = new LinearLayout(this);
        inputBar.setOrientation(LinearLayout.HORIZONTAL);
        inputBar.setBackgroundColor(0xCC202020);
        inputBar.setPadding(8, 8, 8, 8);
        inputBar.setVisibility(View.GONE);

        input = new EditText(this);
        input.setSingleLine(true);
        input.setHint("在此输入，会发送到虚拟机");
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(0xFF9E9E9E);
        input.setBackgroundColor(0xFF303030);
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (!suppressText) {
                    sendTextDiff(s.toString());
                }
            }
        });
        LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        inputBar.addView(input, inputParams);

        inputBar.addView(button("回车", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendKeysym(0xFF0D);
            }
        }));
        inputBar.addView(button("收起", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleKeyboard();
            }
        }));
        root.addView(inputBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));

        setContentView(root);
    }

    private void updateRightButton() {
        rightButton.setText(rightArmed ? "右键:开" : "右键:关");
        view.setPressMask(rightArmed ? 4 : 1);
    }

    private void toggleKeyboard() {
        if (inputBar.getVisibility() == View.GONE) {
            inputBar.setVisibility(View.VISIBLE);
            input.requestFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            }
        } else {
            inputBar.setVisibility(View.GONE);
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
            }
            input.clearFocus();
            suppressText = true;
            input.setText("");
            suppressText = false;
            lastText = "";
        }
    }

    private void sendTextDiff(String now) {
        int common = 0;
        int max = Math.min(lastText.length(), now.length());
        while (common < max && lastText.charAt(common) == now.charAt(common)) {
            common++;
        }
        for (int i = common; i < lastText.length(); i++) {
            sendKeysym(0xFF08);
        }
        for (int i = common; i < now.length(); i++) {
            sendChar(now.charAt(i));
        }
        lastText = now;
    }

    private void sendChar(char c) {
        if (c >= 0x20 && c <= 0x7E) {
            sendKeysym(c);
        } else if (c == '\n') {
            sendKeysym(0xFF0D);
        } else if (c == '\t') {
            sendKeysym(0xFF09);
        }
    }

    private void sendKeysym(int keysym) {
        if (client != null) {
            client.sendKey(keysym, true);
            client.sendKey(keysym, false);
        }
    }

    private void sendCtrlAltDel() {
        if (client == null) {
            return;
        }
        client.sendKey(0xFFE3, true);
        client.sendKey(0xFFE9, true);
        client.sendKey(0xFFFF, true);
        client.sendKey(0xFFFF, false);
        client.sendKey(0xFFE9, false);
        client.sendKey(0xFFE3, false);
    }

    private void connect() {
        if (destroyed) {
            return;
        }
        retryScheduled = false;
        status.setText(retries == 0 ? "正在等待虚拟机启动…" : "正在连接虚拟机… (" + retries + ")");
        status.setVisibility(View.VISIBLE);
        client = new RfbClient(HOST, PORT, null, this);
        client.start();
    }

    private void scheduleRetry() {
        if (destroyed || retryScheduled) {
            return;
        }
        retryScheduled = true;
        retries++;
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) {
                    connect();
                }
            }
        }, 1000);
    }

    @Override
    public void onConnected(final int width, final int height) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                everConnected = true;
                retries = 0;
                status.setVisibility(View.GONE);
                view.setFramebuffer(width, height);
            }
        });
    }

    @Override
    public void onFrame(final int[] pixels, final int width, final int height) {
        if (destroyed || !framePending.compareAndSet(false, true)) {
            return;
        }
        handler.post(new Runnable() {
            @Override
            public void run() {
                framePending.set(false);
                if (!destroyed) {
                    view.update(pixels, width, height);
                }
            }
        });
    }

    @Override
    public void onDisconnected(final String reason) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                if (everConnected) {
                    status.setText(reason);
                    status.setVisibility(View.VISIBLE);
                    handler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (!destroyed) {
                                finish();
                            }
                        }
                    }, 1200);
                } else {
                    scheduleRetry();
                }
            }
        });
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (inputBar.getVisibility() == View.VISIBLE && input.hasFocus()) {
            return super.dispatchKeyEvent(event);
        }
        int keysym = keysymFor(event);
        if (keysym != 0 && client != null) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                client.sendKey(keysym, true);
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                client.sendKey(keysym, false);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private int keysymFor(KeyEvent event) {
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DEL:
                return 0xFF08;
            case KeyEvent.KEYCODE_FORWARD_DEL:
                return 0xFFFF;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                return 0xFF0D;
            case KeyEvent.KEYCODE_TAB:
                return 0xFF09;
            case KeyEvent.KEYCODE_ESCAPE:
                return 0xFF1B;
            case KeyEvent.KEYCODE_DPAD_UP:
                return 0xFF52;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return 0xFF54;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return 0xFF51;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return 0xFF53;
            case KeyEvent.KEYCODE_MOVE_HOME:
                return 0xFF50;
            case KeyEvent.KEYCODE_MOVE_END:
                return 0xFF57;
            case KeyEvent.KEYCODE_PAGE_UP:
                return 0xFF55;
            case KeyEvent.KEYCODE_PAGE_DOWN:
                return 0xFF56;
            case KeyEvent.KEYCODE_INSERT:
                return 0xFF63;
            case KeyEvent.KEYCODE_CTRL_LEFT:
            case KeyEvent.KEYCODE_CTRL_RIGHT:
                return 0xFFE3;
            case KeyEvent.KEYCODE_ALT_LEFT:
            case KeyEvent.KEYCODE_ALT_RIGHT:
                return 0xFFE9;
            case KeyEvent.KEYCODE_SHIFT_LEFT:
            case KeyEvent.KEYCODE_SHIFT_RIGHT:
                return 0xFFE1;
            case KeyEvent.KEYCODE_META_LEFT:
            case KeyEvent.KEYCODE_META_RIGHT:
                return 0xFFE7;
            default:
                if (event.getKeyCode() >= KeyEvent.KEYCODE_F1
                        && event.getKeyCode() <= KeyEvent.KEYCODE_F12) {
                    return 0xFFBE + (event.getKeyCode() - KeyEvent.KEYCODE_F1);
                }
                int unicode = event.getUnicodeChar(event.getMetaState());
                if (unicode >= 0x20 && unicode <= 0x7E) {
                    return unicode;
                }
                return 0;
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (client != null) {
            client.close();
        }
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
