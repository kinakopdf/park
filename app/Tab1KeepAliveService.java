package jp.kinako.house;

public class Tab1KeepAliveService extends BaseKeepAliveService {
    @Override protected int tabIndex() { return 1; }
    @Override protected Class<?> activityClass() { return Tab1Activity.class; }
}
