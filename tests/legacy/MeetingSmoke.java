import com.meeting.dao.MeetingDao;
import com.meeting.dao.UserDao;

/** 只读冒烟：验证 D3 新增的 MeetingDao 与现有表结构一致（不会写库）。 */
public class MeetingSmoke {

    public static void main(String[] args) throws Exception {
        MeetingDao dao = new MeetingDao();
        System.out.println("[1] 用户 admin 的会议数（findByUser limit 10）= " + dao.findByUser(1, 10).size());
        System.out.println("[2] 关键字检索（admin, \"会议\"）= " + dao.search(1, "会议").size());
        System.out.println("[3] 管理员全量检索（scope=admin, \"纪要\"）= "
                + dao.searchByScope(1, true, "纪要").size());
        System.out.println("[4] findByUser 前 3 条 = ");
        dao.findByUser(1, 3).forEach(m -> System.out.println("      " + m));
        System.out.println("[5] 登录仍正常 = " + new UserDao().login("admin", "123456"));
    }
}
