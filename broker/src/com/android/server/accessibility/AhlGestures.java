package com.android.server.accessibility;

import android.accessibilityservice.GestureDescription.GestureStep;
import android.accessibilityservice.IAccessibilityServiceClient;
import android.os.Looper;
import android.view.MotionEvent;
import java.util.List;
import java.util.function.Consumer;

/**
 * The gestures of accessibility services (dispatchGesture): AOSP's MotionEventInjector, unchanged, turns the gesture steps
 * into touch events at their times and reports the result to the service. On Android it is the first stage of the
 * AccessibilityInputFilter; here its events go straight to the input of the window under the gesture (the sink). In this
 * package for the trace manager, which only logs when tracing is on (never here).
 */
public final class AhlGestures implements EventStreamTransformation {
    private final MotionEventInjector injector;
    private final Consumer<MotionEvent> sink;

    public AhlGestures(Looper looper, Consumer<MotionEvent> sink) {
        this.sink = sink;
        injector = new MotionEventInjector(looper, AccessibilityTraceManager.getInstance(null, null, new Object()));
        injector.setNext(this);
    }
    public void inject(List<GestureStep> steps, IAccessibilityServiceClient client, int sequence, int displayId, boolean tool) {
        injector.injectEvents(steps, client, sequence, displayId, tool);
    }
    @Override public void onMotionEvent(MotionEvent event, MotionEvent rawEvent, int policyFlags) { sink.accept(MotionEvent.obtain(event)); }
    @Override public void setNext(EventStreamTransformation next) {}
    @Override public EventStreamTransformation getNext() { return null; }
}
