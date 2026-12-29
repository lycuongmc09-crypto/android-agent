package dev.agenthub.shizuku;

import android.os.Parcel;
import android.os.Parcelable;

/** AIDL parcelable for shell execution results crossing the Shizuku binder. */
public class ExecResult implements Parcelable {
    public String stdout = "";
    public String stderr = "";
    public int exitCode = -1;
    public boolean timedOut = false;
    public String via = "shizuku";

    public ExecResult() {
    }

    private ExecResult(Parcel in) {
        stdout = in.readString();
        stderr = in.readString();
        exitCode = in.readInt();
        timedOut = in.readByte() != 0;
        via = in.readString();
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeString(stdout);
        dest.writeString(stderr);
        dest.writeInt(exitCode);
        dest.writeByte((byte) (timedOut ? 1 : 0));
        dest.writeString(via);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<ExecResult> CREATOR = new Creator<ExecResult>() {
        @Override
        public ExecResult createFromParcel(Parcel in) {
            return new ExecResult(in);
        }

        @Override
        public ExecResult[] newArray(int size) {
            return new ExecResult[size];
        }
    };
}
