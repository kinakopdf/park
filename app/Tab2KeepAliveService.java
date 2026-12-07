package jp.kinako.house;

public class Tab2KeepAliveService extends BaseKeepAliveService {
    @Override protected int tabIndex() { return 2; }
    @Override protected Class<?> activityClass() { return Tab2Activity.class; }
}
