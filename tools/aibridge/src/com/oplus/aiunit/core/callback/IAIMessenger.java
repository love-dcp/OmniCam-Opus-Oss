package com.oplus.aiunit.core.callback;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import com.oplus.aiunit.core.FramePackage;

/** 编译占位：运行时由相机进程里的 com.oplus.aiunit.core.callback.IAIMessenger 提供 */
public interface IAIMessenger extends IInterface {
    int send(FramePackage frame);

    abstract class Stub extends Binder implements IAIMessenger {
        public static final String DESCRIPTOR = "com.oplus.aiunit.core.callback.IAIMessenger";

        public static IAIMessenger asInterface(IBinder binder) {
            return null;
        }

        @Override
        public IBinder asBinder() {
            return this;
        }
    }
}
