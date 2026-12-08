package com.littlesauce.skipad.rule

/**
 * 由 tools_compile/compile_rules.py 从 GKD 规则库 + 人工词库编译生成，**不要手改**。
 *
 * 数据来源：https://github.com/gkd-kit/subscription（MIT）+ tools_compile/knowhow.py
 *   扫描 610 个应用的规则文件（词表补录范围：all）
 *   生成时间：2026-12-05
 *
 * 收录原则：只收「让这一屏广告消失」的语义。
 * 任何含 支付 / 付款 / 购买 / 充值 / 领取 / 红包 / 开通 / 会员 / VIP 的词或 id，
 * 以及「关闭广告的原因 / 反馈 / 举报」这类点进去是反馈页的文案，
 * 在编译期就被丢弃 —— **生成出来的表里不存在这类字符串**。
 *
 * 五级语义（由强到弱）：
 *   SKIP_STRONG      跳过族，命中即可点，位置无关
 *   SOFT_CLOSE_WORDS 关闭 / 拒绝 / 延后族，必须**精确等于**且祖先链里有整屏广告壳
 *   ACTION_WORDS     不感兴趣 / 屏蔽族，条件同上
 *   SKIP_TOKENS      词元，包含匹配，只在**广告页 + 小控件 + 四角**时计分
 *   CERTAIN_IDS / AD_CONTAINER_IDS / CLOSE_IDS   id 级证据
 */
object RuleTables {

    /** 跳过族：85 条，命中即可点 */
    val SKIP_STRONG: Array<String> = arrayOf(
        "SKIP", "Skip", "Skip Ad", "Skip Ads",
        "click here to skip", "click to skip", "skip", "skip >",
        "skip >>", "skip ad", "skip ads", "skip advertisement",
        "skip all", "skip intro", "skip now", "skip the ad",
        "skip this ad", "skip video", "skip »", "tap here to skip",
        "tap to skip", "一键跳过", "快速跳过", "点击跳过",
        "点击跳过广告", "点我跳过", "点此跳过", "略过",
        "略過", "直接跳过", "直接跳過", "立即跳过",
        "立即跳過", "自动跳过", "跳过", "跳过全部广告",
        "跳过前情", "跳过前情提要", "跳过启动广告", "跳过启动页",
        "跳过广告", "跳过广告动画", "跳过广告视频", "跳过开场",
        "跳过开场动画", "跳过开场广告", "跳过开屏", "跳过开屏广告",
        "跳过当前广告", "跳过所有广告", "跳过本广告", "跳过本广告视频",
        "跳过本片段", "跳过本视频", "跳过本集", "跳过本页",
        "跳过此处", "跳过此广告", "跳过此条广告", "跳过此页",
        "跳过片头", "跳过片头广告", "跳过片头曲", "跳过片头片尾",
        "跳过片尾", "跳过片尾曲", "跳过视频", "跳过视频广告",
        "跳过该广告", "跳过该条广告", "跳过该页", "跳过过场",
        "跳过过场动画", "跳过这条广告", "跳过这段", "跳过预告",
        "跳过预告片", "跳過", "跳過廣告", "跳過此廣告",
        "跳過視頻", "跳過該廣告", "马上跳过", "點擊跳過",
        "點此跳過"
    )

    /** 软关闭族：218 条，需精确命中 + 广告壳 */
    val SOFT_CLOSE_WORDS: Array<String> = arrayOf(
        "CLOSE", "Cancel", "Close", "Close ad panel",
        "Close the ad", "Dismiss", "Got it", "I know",
        "Later", "No Thanks", "Not Now", "Not now",
        "OK", "Ok", "cancel", "cancel ad",
        "cancel_circle", "close", "close ad", "close ads",
        "close button", "close it", "close now", "close popup",
        "close the ad", "close this ad", "close x", "closeGray",
        "dismiss", "dismiss ad", "dismiss this ad", "later",
        "maybe later", "no thank you", "no thanks", "no, thank you",
        "no, thanks", "no,thanks", "not now", "not now!",
        "ok", "一键关闭", "下次一定", "下次再看",
        "下次再說", "下次再说", "下次吧", "下次吧~",
        "下次打开", "下次提醒", "下次添加", "下次观看",
        "不,谢谢", "不了", "不再出現", "不再展示",
        "不再弹出", "不再推送", "不再提醒", "不再显示",
        "不用了", "不用了謝謝", "不用谢谢", "不需要",
        "不需要了", "不，谢谢", "了解", "以后再看",
        "以后再看吧", "以后再说", "以后再说吧", "以后吧",
        "以后提醒", "以后观看", "以後再說", "先不用",
        "关闭", "关闭介绍", "关闭全部", "关闭公告",
        "关闭卡片", "关闭取消", "关闭启动广告", "关闭喵",
        "关闭它", "关闭并继续", "关闭并返回", "关闭并退出",
        "关闭广告", "关闭广告位", "关闭广告卡片", "关闭广告喵",
        "关闭广告弹窗", "关闭广告横幅", "关闭广告面板", "关闭开屏广告",
        "关闭弹层", "关闭弹屏", "关闭弹框", "关闭弹框按钮",
        "关闭弹窗", "关闭当前内容", "关闭当前广告", "关闭当前界面",
        "关闭当前窗口", "关闭当前页面", "关闭悬浮广告", "关闭悬浮窗",
        "关闭所有", "关闭按钮", "关闭掉", "关闭提示",
        "关闭提示框", "关闭插屏广告", "关闭暂停页", "关闭本广告",
        "关闭本次展示", "关闭横幅", "关闭此内容", "关闭此广告",
        "关闭此提示", "关闭此条广告", "关闭此窗口", "关闭此页面",
        "关闭浮层", "关闭浮窗", "关闭界面", "关闭窗口",
        "关闭简介", "关闭该广告", "关闭该提示", "关闭该条广告",
        "关闭返回", "关闭这个", "关闭这条广告", "关闭面板",
        "关闭页面", "关闭预览", "取消", "取消操作",
        "取消本次", "好的", "已了解", "快速关闭",
        "忽略", "忽略广告", "忽略提醒", "忽略本次",
        "忽略此广告", "忽略此页", "忽略该广告", "忽略这次",
        "我不需要", "我已知晓", "我知道啦", "我覺得不行",
        "拒绝", "明白", "明白了", "暂不体验",
        "暂不使用", "暂不允许", "暂不参与", "暂不参与此活动",
        "暂不开启", "暂不打开", "暂不打开此页面", "暂不接收",
        "暂不查看", "暂不观看", "暂不设置", "暂不需要",
        "暂时不用", "暂时不要", "暫不", "暫不允許",
        "暫不開啟", "暫不需要", "果断拒绝", "残忍地拒绝",
        "残忍拒绝", "点击关闭", "点我关闭", "点此关闭",
        "狠心拒绝", "略過廣告", "直接关闭", "知晓了",
        "稍后", "稍后体验", "稍后再试", "稍后再说",
        "稍后处理", "稍后提醒", "稍后播放", "稍后观看",
        "稍后观看广告", "稍后阅读", "立即关闭", "算了",
        "谢谢，不用", "跳过片", "跳过空白", "跳过，进入首页",
        "轻松关闭", "關閉", "關閉並返回", "關閉廣告",
        "關閉彈層", "關閉彈框", "關閉彈窗", "關閉此廣告",
        "關閉此視窗", "關閉此頁面", "關閉視窗", "關閉該廣告",
        "關閉頁面", "马上关闭"
    )

    /** 动作型关闭（不感兴趣 / 屏蔽）：36 条，需精确命中 + 广告壳 */
    val ACTION_WORDS: Array<String> = arrayOf(
        "block", "block ad", "block this ad", "dislike",
        "hide", "hide ad", "hide ads", "hide this ad",
        "not interested", "不感兴趣", "不感兴趣了", "不感兴趣，减少此类内容",
        "不感兴趣，减少此类广告", "不感興趣", "不看此类内容", "内容不感兴趣",
        "减少此类内容", "减少此类广告", "对此内容不感兴趣", "对此广告不感兴趣",
        "对该内容不感兴趣", "对该内容不感兴趣。", "对该广告不感兴趣", "屏蔽",
        "屏蔽广告", "屏蔽此广告", "屏蔽此类广告", "屏蔽该广告",
        "已不感兴趣", "折叠广告", "收起广告", "收起此广告",
        "隐藏", "隐藏广告", "隐藏此广告", "隐藏该广告"
    )

    /** 泛跳过（引导/教程/登录）：21 条，**只在广告页内**才认 */
    val SKIP_GENERIC: Array<String> = arrayOf(
        "skip for now", "skip login", "skip onboarding",
        "skip setup", "skip tutorial", "skip welcome",
        "跳过介绍", "跳过并继续", "跳过引导",
        "跳过教程", "跳过新手引导", "跳过欢迎页",
        "跳过此步", "跳过继续", "跳过设置",
        "跳过说明", "跳过这一步", "跳过进入",
        "跳过首屏", "跳過引導", "跳過教學"
    )

    /** 词元：50 条，包含匹配，只在广告页内计分 */
    val SKIP_TOKENS: Array<String> = arrayOf(
        "not interested", "dismiss this", "no thanks",
        "skip this", "dislike", "dismiss",
        "not now", "ignore", "Close",
        "block", "close", "Skip",
        "skip", "下次再说", "不再弹出",
        "不再提醒", "不再显示", "不感兴趣",
        "不感興趣", "以后再说", "关闭广告",
        "关闭弹窗", "关闭提示", "关闭浮层",
        "关闭窗口", "关闭页面", "忽略本次",
        "残忍拒绝", "直接关闭", "稍后再说",
        "跳過廣告", "關閉廣告", "關閉彈窗",
        "隐藏广告", "关闭并", "关闭此",
        "屏蔽此", "关闭", "取消",
        "屏蔽", "忽略", "无视",
        "暂不", "暫不", "無視",
        "略过", "略過", "跳过",
        "跳過", "關閉"
    )

    /** 硬黑名单：114 条。词元/泛跳过是包含匹配，命中后必须再过这一道 */
    val DANGER_SUBSTR: Array<String> = arrayOf(
        "SVIP", "VIP", "buy",
        "cart", "checkout", "download",
        "install", "member", "order",
        "pay", "premium", "purchase",
        "recharge", "report ad", "subscribe",
        "svip", "vip", "下单",
        "下單", "下載", "下載安裝",
        "下载", "下载安装", "不再提示",
        "为什么看到", "举报", "付款",
        "优惠", "会员", "倍速",
        "優惠", "充值", "免費",
        "免费", "全屏", "关于此广告",
        "勾选", "勾選", "升級",
        "升级", "原因", "反饋",
        "反馈", "安装", "安裝",
        "开通", "开通会员", "弹幕",
        "彈幕", "惊喜", "投屏",
        "投訴", "投诉", "折扣",
        "抽奖", "抽獎", "授权",
        "授權", "推荐", "推薦",
        "提现", "提現", "支付",
        "更新", "會員", "权限",
        "權限", "注册", "清晰度",
        "為什麼看到", "版本", "版本号",
        "登录", "登錄", "知道了",
        "礼包", "福利", "禮包",
        "秒杀", "秒殺", "积分",
        "積分", "签到", "簽到",
        "紅包", "結算", "續費",
        "红包", "结算", "续费",
        "舉報", "訂閱", "記住",
        "註冊", "評價", "評論",
        "订阅", "记住", "评价",
        "评论", "購買", "购买",
        "通知", "重装", "金币",
        "金幣", "開通", "關於此廣告",
        "限时", "限時", "静音",
        "領取", "领取", "驚喜"
    )

    /** 自证 id：24 条，命名本身即说明是跳过/关闭控件 */
    val CERTAIN_IDS: Array<String> = arrayOf(
        "ad_ima_skip", "ad_skip", "ad_skip_text", "ad_skip_time",
        "btn_skip", "c_ad_skip_view_btn", "hiad_skip_text", "ksad_skip_view_skip",
        "ksad_splash_circle_skip_left_view", "ksad_splash_circle_skip_view", "modern_skip_ad_text", "skip",
        "skip_ad_button", "skip_ad_button_text", "skip_ad_text", "skip_bottom_view",
        "skip_button", "skip_parent_view", "skipbannerad", "tme_ad_skip_button",
        "tt_splash_skip_btn", "tv_skip", "tv_title_bar_skip", "tvskip"
    )

    /** 广告容器 id：36 条，用来判定广告页 */
    val AD_CONTAINER_IDS: Array<String> = arrayOf(
        "ad_container", "ad_container_fl", "adcontainer", "adcontainerlay",
        "advert_close", "advertise_view_ad", "advertisement_countdown_ccd", "advertising_container",
        "doc_end_ad_container_main", "external_ad_content", "fl_ad_container", "fl_advert_container",
        "fl_close_advertise", "fl_splash_container", "flcsjadcontainer", "floatadcontainer",
        "frame_ad_splash_container", "home_advertising_iv_close", "homepage_advert_pb", "interact_ad_root",
        "iv_advert", "iv_advertisement_widget_close", "ksad_container", "ksad_splash_root_container",
        "native_ad_container", "native_splash_view", "rl_splash_container", "rladview",
        "sl_ad_root", "splash_ad_container", "splash_adv_ship", "splash_container",
        "splash_container1", "splash_container_half_size", "splashadcontainer", "tp_splash_container_id"
    )

    /** 通用关闭 id：314 条，需广告页佐证 */
    val CLOSE_IDS: Array<String> = arrayOf(
        "action_close", "actiondialogclose", "ad__feedback_close_dialog_button", "ad_cancel",
        "ad_close", "ad_close2", "ad_close_btn", "ad_close_but",
        "ad_close_iv", "ad_closead_nointerest", "ad_direct_close", "ad_iv_close",
        "ad_read_close", "adbannerclose", "adtagclose", "afterlogin_cancel",
        "announce_ad_close_btn", "anythink_myoffer_banner_close", "anythink_myoffer_btn_close_id", "app_update_later_button",
        "apperience_close", "banner_item_close", "bn_cancel", "bookshelf_book_item_direct_close",
        "bottomcloseimg", "bt_cancel", "bt_cancel_tips", "btn_cancel",
        "btn_cancelupdate", "btn_close", "btn_dismiss", "btn_later",
        "btn_remind_close", "btn_update_cancel", "btn_update_close", "btncancel",
        "btnclose", "btnhongbaoclose", "button_cancel", "button_close",
        "button_close_ad", "campaign_dialog_close_image", "cancel_btn", "cancel_button",
        "cancel_tv", "cancel_update", "canceltv", "cancelversiontv",
        "card_close", "child_mode_cancel_button", "cll_all_pic_close", "cll_line_single_ad_close",
        "close-button", "close_ad", "close_b_t_a_i_b_no_compliance", "close_banner",
        "close_btn", "close_button", "close_dialog_lv", "close_float_button",
        "close_float_recommend", "close_icon", "close_image_view", "close_img",
        "close_img_banner", "close_iv", "close_layout", "close_m_image_left_text_right_app_compliance",
        "close_m_image_left_text_right_no_compliance", "close_new_func_guide_dialog_imageview", "close_photo", "close_pop",
        "close_product_send", "close_push_guide_window", "close_pymk", "close_red_packet",
        "close_rl", "close_tips", "close_view", "closebtn",
        "closebutton", "closeclick", "closefloatarea", "closegray",
        "closeicon", "closeimageview", "closeimg", "closeiv",
        "closeview", "closewv", "countdown_btn_close", "createskipview",
        "custom_dialog_cancel_button", "dialog_ad_close", "dialog_button_cancel", "dialog_cancel",
        "dialog_close", "dialog_close_button", "dialog_close_icon", "dialog_dismiss_btn_two",
        "dialog_full_image_close", "dialog_home_close", "dialog_home_notice_image_close", "dialog_home_pop_close_button",
        "dialog_lucky_prize_close", "dialog_welfare_card_close", "dismiss_btn", "dismissntfimgview",
        "download_pps_close", "draw_dialog_iv_close", "feedback_close", "fl_close",
        "floating_close_btn", "game_header_close", "gdt_v2_banner_ad_close_btn", "gg_dialog_base_close",
        "gift_close_iv", "hiad_banner_close_button", "home_banner_ad_spread_close", "home_float_close",
        "home_xuanfu_close", "homepage_popup_window_close_btn", "host_close_firework", "host_dialog_cancel_iv",
        "host_dialog_close", "host_game_close_tv", "host_tv_update_later", "ib_close",
        "icclose", "icft_close", "id_close", "idivclose",
        "ifv_close", "ig_ad_close", "ignore_permanently", "ignore_this",
        "image_ad_close", "imagebutton_banner_close", "imagebutton_popup_close", "imageview_close",
        "img_cf_view_close", "img_close", "img_close_btn", "img_close_coupon",
        "img_close_dialog", "img_close_float_window", "img_close_floating_ad_cmb", "img_close_focus",
        "img_close_push", "img_cmb_drag_pendant_close", "img_dialog_ad_close", "img_operation_close",
        "img_question_banner_close", "imgclose", "imgclosehomepagedialog", "imgv_close",
        "interstitial_close", "item_banner_ad_close_icon", "item_close_image", "iv_ad_close",
        "iv_ad_direct_close", "iv_big_close", "iv_bill_home_cancel", "iv_cancel",
        "iv_close", "iv_close_ad", "iv_close_bt", "iv_close_community_ad",
        "iv_close_dialog_button", "iv_close_dlg", "iv_close_envelope", "iv_close_filled",
        "iv_close_icon", "iv_close_tip", "iv_dialog_close_one", "iv_dialog_operation_close",
        "iv_dismiss", "iv_egg_close", "iv_float_close", "iv_float_read_continue_close",
        "iv_float_window_close", "iv_floating_close", "iv_information_ad_close", "iv_inner_button_close",
        "iv_notify_permission_close", "iv_overlay_close", "iv_push_tips_close", "iv_right_bottom_close",
        "iv_theme_close_btn", "iv_topic_close_in_image", "iv_topic_close_in_pps", "iv_topic_left_close",
        "iv_upgrade_close", "iv_version_close", "ivadclose", "ivcancel",
        "ivclose", "ivclosead", "ivfloatclose", "jad_feed_close",
        "js_close_btn", "ksad_auto_close_btn", "later", "layout_close",
        "linear_close", "ll_close", "llclose", "location_dialog_close_iv",
        "logo-close-btn", "main_ad_broadside_close_real", "main_ad_close_real", "main_ad_top_home_iv_close",
        "main_close", "main_close_layout", "main_img_close", "main_iv_close",
        "main_login_guide_close", "main_play_ad_close_real", "market_feedback_dialog_close", "marketing_close_icon",
        "mclosebtn", "md_dialog_cm_close_btn", "message_pushlayout_close", "mimo_interstitial_close_img",
        "mix_img_close", "monthreportdialogclosebtn", "msg_close", "mupgradedialogcancel",
        "mv_close_btn", "my_ad_center_close_icon", "nativeclose", "notice_dialog_cancel_iv",
        "notificationsettingclosebtn", "old_baby_close", "open_notification_close", "operational_activities_content_close",
        "pendant_close", "permission_cancel", "photo_sensitive_close", "pop_close",
        "popup_close", "pps_close", "pps_img_video_close", "prod_close_image",
        "promote_ad_cancel", "promote_banner_close", "promotion_close", "push_close",
        "reading__app_ad_view__close", "reward_dialog_close", "right_close_ad_text", "rl_ad_close",
        "rl_banner_close", "rl_close_content", "rl_close_pps", "rl_screen_ad_close",
        "scoreduitangcancel", "search_banner_ad_close", "shopping_close", "siv_close",
        "siv_dialog_close", "skip_button", "store_feed_layer_close", "suite_completed_close_ad_button",
        "tips_close", "tishi-close", "top_close_button", "touch_bottom_bar_bubble_close_iv",
        "trans_cancel", "treehole_banner_close", "tt_bu_close", "tt_reward_full_count_down_after_close",
        "tv_cancel", "tv_close", "tv_close_time", "tv_dialog_cancel",
        "tv_ignore", "tv_ignore_this_version", "tv_nj_later", "tv_update_cancel",
        "tv_upgrade_cancel", "tvcancel", "tvclose", "unified_ad_close",
        "update_btn_cancel", "update_button_cancel", "update_cancel", "update_cancel_tv",
        "update_cbx_ignore_version", "update_close", "update_imageview_cancel_v2", "upgrade_cancel",
        "upgrade_dialog_cancel", "upgrade_dialog_close_btn", "v_close", "va_dialog_cancel",
        "vclose", "vclosepromotionview", "view_ad_close", "view_alert_cancel",
        "view_close", "view_locate_close", "vision_btn_cancel", "vnotificationitemclose",
        "webview-close", "wm_upgrade_force_cancel", "x_play_ad_banner_close_real", "x_upgrade_cancel",
        "xm_ad_close_real", "yellow-tip-close", "yellow_banner_close", "young_close_btn",
        "young_dialog_close", "ypd_alert_close_image"
    )

    // ---------------------------------------------------------------- 统计
    const val STAT_STRONG = 85
    const val STAT_SOFT = 218
    const val STAT_ACTION = 36
    const val STAT_GENERIC = 21
    const val STAT_TOKENS = 50
    const val STAT_WORDS = 410
    const val STAT_CLOSE = 314
    const val STAT_APPS = 610
    const val SOURCE = "GKD subscription (MIT) + knowhow"
    const val BUILD_STAMP = "2026-12-05"
}
