import java.util.Random;

public class JmapDemo {

    private static final Random RANDOM = new Random();

    public static void main(String[] args) throws Exception {
        System.out.println("PID: " + ProcessHandle.current().pid());
        System.out.println("每 3 秒循环一次，按 Ctrl+C 退出，等着 Arthas 来观测");

        while (true) {
            // 1. 正常业务：查用户订单
            String result = queryOrder("user_" + RANDOM.nextInt(100));
            System.out.println("查询结果: " + result);

            // 2. 偶发异常：user_7 是黑名单，会抛异常
            try {
                checkBlacklist("user_" + RANDOM.nextInt(10));
            } catch (RuntimeException e) {
                System.out.println("异常捕获: " + e.getMessage());
            }

            Thread.sleep(3000);
        }
    }

    // ====== 观测目标 1：有参数、有返回值 ======
    public static String queryOrder(String userId) {
        // 模拟查库耗时
        sleepMs(50 + RANDOM.nextInt(100));
        return "Order-" + userId + "-" + System.currentTimeMillis() % 10000;
    }

    // ====== 观测目标 2：会抛异常 ======
    public static void checkBlacklist(String userId) {
        if ("user_7".equals(userId)) {
            throw new RuntimeException("黑名单用户拒绝访问: " + userId);
        }
        sleepMs(10);
    }

    // ====== 观测目标 3：耗时瓶颈（trace 实战用） ======
    public static void sleepMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
