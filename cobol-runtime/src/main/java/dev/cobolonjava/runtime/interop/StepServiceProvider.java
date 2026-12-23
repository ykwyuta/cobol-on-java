package dev.cobolonjava.runtime.interop;

/**
 * ジョブのステップへ、サブシステムのサービスを差し込む入口 (設計 90 §14、暫定判断 P-205)。
 *
 * <p>{@code java.util.ServiceLoader} で引く。Db2 の接続のように、ホストではジョブがどこかへ書かなくても
 * 使えるものを、翻訳したプログラムとシステムのプログラムの両方へ渡す。
 */
public interface StepServiceProvider {

    /** ステップの初めに 1 度呼ぶ。設定が無く、渡すものが無ければ {@code null}。 */
    StepService open();

    /** 1 つのステップで使うサービス。 */
    interface StepService {

        /** ステップの実行文脈へ登録する。 */
        void register(RuntimeServices.Builder services);

        /**
         * プログラムが 1 つ終わった。1 つのステップの中で TSO が何本も動かせば、そのたびに呼ぶ。
         *
         * @param abended 異常終了したか。更新を戻すか確定するかがこれで決まる
         */
        void programEnded(boolean abended);
    }
}
