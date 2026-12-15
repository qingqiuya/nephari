package top.nephari.priv.adb;

import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;

/**
 * Parcelable 包装：把 IBinder 塞进 Bundle，跨进程递 binder 用。
 *
 * 来源（只读参考）：Shizuku `ShizukuService.java:46,600` / `ServiceStarter.java:14`
 * 都在用它把 binder 放进 Bundle 再 call() 过去；但 Shizuku 的实现不在我们手上的
 * `api/` 子仓（本地为空，见 内部设计文档 §6.4）
 * ⇒ 这里自己写一份（几十行）。
 *
 * ★ 纪律：**这个类的名字两边必须一模一样**（App 进程与 shell 进程都要有同名类），
 *   因为 Parcelable 跨进程是按类名 + ClassLoader 反序列化的。App 侧在
 *   `app/src/main/java/top/nephari/priv/adb/`，shell 侧由 adb-shell/build.sh 一起编。
 */
public class BinderContainer implements Parcelable {

    public IBinder binder;

    public BinderContainer(IBinder binder) {
        this.binder = binder;
    }

    protected BinderContainer(Parcel in) {
        this.binder = in.readStrongBinder();
    }

    @Override
    public void writeToParcel(Parcel out, int flags) {
        out.writeStrongBinder(binder);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<BinderContainer> CREATOR = new Creator<BinderContainer>() {
        @Override
        public BinderContainer createFromParcel(Parcel in) {
            return new BinderContainer(in);
        }

        @Override
        public BinderContainer[] newArray(int size) {
            return new BinderContainer[size];
        }
    };
}
