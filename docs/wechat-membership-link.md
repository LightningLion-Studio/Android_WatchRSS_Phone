# 微信云会员入口（手机 1.4.2-22，164）

## 用户操作

账号页和云同步页的「购买云同步会员」共用一个入口。系统接受打开请求，只能证明 Android 已接收链接。浏览器提示失效、微信未打开或链接被停用时，请在微信搜索小程序「腕上RSS」，登录同一账号，选择「我的」→「会员与购买」→「云会员」。按钮下方保留此路径，无可用链接或系统拒绝打开时另有弹窗。

163 固定使用 https://wxmpurl.cn/kck25HzrRpc ，到期时间为北京时间 2026-12-20 15:26:38。现有安装不会读取新字段，需要升级或手动进入小程序。164 首次过渡使用 https://wxmpurl.cn/t4gO0PlGuHn ，北京时间 2027-01-14 16:18:26 到期。两条链接均经微信 query_urllink 核对，指向同一正式版小程序 pages/membership/membership，原始 query 为空。

## 轮换与停用

沿用 GET /functions/v1/client-config，platform=phone，appVersionCode 从 164 开始。顶层字段示例

    "wechatMembershipLink": {"url":"https://wxmpurl.cn/t4gO0PlGuHn","expiresAt":1799914706000}

- 仅接受两个字段。url 必须整串匹配 https://wxmpurl\.cn/[A-Za-z0-9]{6,64}，expiresAt 为 13 位 Unix 毫秒整数。按设备时钟提前 60 秒停止分发。运维必须在配置前核对目标小程序、正式环境、页面、空 query 及真实到期时间。域名检查不能确认这些信息。
- 首次未见该字段时，旧后端、离线或超时允许限时过渡。首次收到已接受配置中的该字段后，持久化远端接管标记。明确关闭使用 null。字段非法、已过期或接管后被移除均停止跳转。回退时下发有效新值，避免回退 configVersion。
- 沿用前台刷新和本地缓存。刷新周期受配置 TTL 限制，最长 600 秒。点击时缓存已过刷新期或链接不可用会尝试更新，最多等待 1.5 秒。网络失败时允许使用同次开机内仍有效的缓存（最长 7 天），离线设备不会即时收到撤销。配置存储未就绪时禁止跳转。
- 已登录时沿用短期交接参数 cq，值为 t= 加一次性凭据，经 URI 编码。签发失败、超时（3 秒）、已过期或签发中换链时仅打开无参数地址。撤销、退出页面或切换会话时停止原操作。禁止记录完整跳转 URL 或凭据。

## 本地验证

使用 MockWebServer 与 Robolectric，运行 ClientConfigRepositoryTest、WeChatPurchaseLinkTest、WeChatPurchaseNavigationTest 和 WeChatHandoffHttpTest。核对冷启动、旧响应、新链轮换、撤销、过期前刷新、失效提示、编码和会话取消。测试仅覆盖 Android Intent 分发，真实微信落地需另验。
