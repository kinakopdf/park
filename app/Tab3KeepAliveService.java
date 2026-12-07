package jp.kinako.house;

public class Tab3KeepAliveService extends BaseKeepAliveService {
    @Override protected int tabIndex() { return 3; }
    @Override protected Class<?> activityClass() { return Tab3Activity.class; }
}
