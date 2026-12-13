// SPDX-License-Identifier: GPL-3.0-or-later
#import <UIKit/UIKit.h>
#import <netdb.h>

@interface PanelCheck : UIViewController
@end
@implementation PanelCheck {
    UILabel *_summary;
    NSString *_http, *_dns;
}
- (void)viewDidLoad {
    [super viewDidLoad];
    self.view.backgroundColor = UIColor.systemBackgroundColor;
    UIDevice.currentDevice.batteryMonitoringEnabled = YES;
    _summary = [UILabel new];
    _summary.numberOfLines = 0;
    _summary.textAlignment = NSTextAlignmentCenter;
    _summary.font = [UIFont preferredFontForTextStyle:UIFontTextStyleBody];
    UIButton *retry = [UIButton buttonWithType:UIButtonTypeSystem];
    [retry setTitle:@"重新测试联网" forState:UIControlStateNormal];
    [retry addTarget:self action:@selector(checkNetwork) forControlEvents:UIControlEventTouchUpInside];
    UIButton *rotate = [UIButton buttonWithType:UIButtonTypeSystem];
    [rotate setTitle:@"切换横竖屏" forState:UIControlStateNormal];
    [rotate addTarget:self action:@selector(rotateScene) forControlEvents:UIControlEventTouchUpInside];
    UIStackView *stack = [[UIStackView alloc] initWithArrangedSubviews:@[_summary, retry, rotate]];
    stack.axis = UILayoutConstraintAxisVertical; stack.spacing = 8;
    stack.translatesAutoresizingMaskIntoConstraints = NO;
    [self.view addSubview:stack];
    UILayoutGuide *safe = self.view.safeAreaLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
      [stack.centerYAnchor constraintEqualToAnchor:safe.centerYAnchor],
      [stack.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor constant:12],
      [stack.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor constant:-12]]];
    for (int i=0; i<4; i++) {
        UIView *mark = [UIView new]; mark.backgroundColor = UIColor.systemTealColor;
        mark.translatesAutoresizingMaskIntoConstraints = NO; [self.view addSubview:mark];
        [NSLayoutConstraint activateConstraints:@[
          [mark.widthAnchor constraintEqualToConstant:14], [mark.heightAnchor constraintEqualToConstant:14],
          i&1 ? [mark.trailingAnchor constraintEqualToAnchor:safe.trailingAnchor] : [mark.leadingAnchor constraintEqualToAnchor:safe.leadingAnchor],
          i&2 ? [mark.bottomAnchor constraintEqualToAnchor:safe.bottomAnchor] : [mark.topAnchor constraintEqualToAnchor:safe.topAnchor]]];
    }
    [self checkNetwork];
}
- (void)checkNetwork {
    _dns = _http = @"…"; [self refresh];
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY,0), ^{
        struct addrinfo *res=NULL; int e=getaddrinfo("example.com",NULL,NULL,&res); if(res)freeaddrinfo(res);
        dispatch_async(dispatch_get_main_queue(),^{ self->_dns = e ? [NSString stringWithFormat:@"%d",e] : @"OK"; [self refresh]; });
    });
    NSMutableURLRequest *request=[NSMutableURLRequest requestWithURL:[NSURL URLWithString:@"https://example.com/"] cachePolicy:NSURLRequestReloadIgnoringLocalCacheData timeoutInterval:15];
    [[[NSURLSession sharedSession] dataTaskWithRequest:request completionHandler:^(NSData *data,NSURLResponse *response,NSError *e){
        BOOL example=[[[NSString alloc] initWithData:data ?: [NSData data] encoding:NSUTF8StringEncoding] containsString:@"Example Domain"];
        NSInteger code=[response isKindOfClass:NSHTTPURLResponse.class] ? ((NSHTTPURLResponse*)response).statusCode : 0;
        dispatch_async(dispatch_get_main_queue(),^{ self->_http=e ? [NSString stringWithFormat:@"error %ld",(long)e.code] : [NSString stringWithFormat:@"%ld %@",(long)code,example?@"Example Domain":@""]; [self refresh]; });
    }] resume];
}
- (void)rotateScene {
    UIWindowScene *s=self.view.window.windowScene;
    BOOL wide = self.view.bounds.size.width > self.view.bounds.size.height;
    [s requestGeometryUpdateWithPreferences:[[UIWindowSceneGeometryPreferencesIOS alloc] initWithInterfaceOrientations:wide ? UIInterfaceOrientationMaskPortrait : UIInterfaceOrientationMaskLandscape] errorHandler:^(NSError *e) {
        NSLog(@"Orientation request: %@", e.localizedDescription);
        UIAlertController *error = [UIAlertController alertControllerWithTitle:@"无法切换方向"
            message:[NSString stringWithFormat:@"%@\n请直接旋转安卓平板，检查窗口尺寸和四角标记。", e.localizedDescription]
            preferredStyle:UIAlertControllerStyleAlert];
        [error addAction:[UIAlertAction actionWithTitle:@"好" style:UIAlertActionStyleDefault handler:nil]];
        [self presentViewController:error animated:YES completion:nil];
    }];
}
- (void)viewDidLayoutSubviews { [super viewDidLayoutSubviews]; [self refresh]; }
- (void)refresh {
    UIWindowScene *scene=self.view.window.windowScene;
    if (!scene) return;
    CGSize window=self.view.bounds.size, pixels=scene.screen.nativeBounds.size;
    NSInteger battery=lround(UIDevice.currentDevice.batteryLevel*100);
    NSString *s=[NSString stringWithFormat:@"PadCheck 8\n%.0f × %.0f pt\n%.0f × %.0f px @%.1fx\nBattery %@\nDNS %@\nHTTPS %@",window.width,window.height,pixels.width,pixels.height,scene.screen.scale,battery<0?@"unknown":[NSString stringWithFormat:@"%ld%%",(long)battery],_dns ?: @"…",_http ?: @"…"];
    if ([_summary.text isEqualToString:s]) return;
    _summary.text=s;
    [s writeToFile:[NSHomeDirectory() stringByAppendingPathComponent:@"Documents/PadCheck8.txt"] atomically:YES encoding:NSUTF8StringEncoding error:nil];
}
@end
@interface PadScene : UIResponder <UIWindowSceneDelegate>
@property(nonatomic,strong) UIWindow *window;
@end
@implementation PadScene
- (void)scene:(UIScene*)scene willConnectToSession:(UISceneSession*)session options:(UISceneConnectionOptions*)options {
    self.window=[[UIWindow alloc] initWithWindowScene:(UIWindowScene*)scene];
    self.window.rootViewController=[PanelCheck new]; [self.window makeKeyAndVisible];
}
@end
@interface PadDelegate : UIResponder <UIApplicationDelegate> @end
@implementation PadDelegate @end
int main(int argc,char**argv){@autoreleasepool{return UIApplicationMain(argc,argv,nil,NSStringFromClass(PadDelegate.class));}}
