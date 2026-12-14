import com.meeting.dao.DbUtil;
import com.meeting.dao.UserDao;
import com.meeting.model.User;

import java.util.Optional;

/** 无界面冒烟测试：验证 JDBC 连接与登录 DAO（与 GUI 登录走同一条代码路径）。 */
public class LoginSmoke {

    public static void main(String[] args) throws Exception {
        System.out.println("[1] statusMessage = " + DbUtil.statusMessage());
        System.out.println("[2] isAvailable   = " + DbUtil.isAvailable());

        Optional<User> ok = new UserDao().login("admin", "123456");
        System.out.println("[3] login(admin/123456) -> " + ok);
        ok.ifPresent(u -> System.out.println("    displayUserType=" + u.displayUserType()
                + " | displayVipStatus=" + u.displayVipStatus()
                + " | passwordLeaked=" + (u.getPassword() != null)));

        System.out.println("[4] login(admin/wrongpw) -> " + new UserDao().login("admin", "wrongpw"));
        System.out.println("[5] register duplicate admin -> " + new UserDao().register("admin", "123456", "x"));
    }
}
