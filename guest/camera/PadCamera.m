#import <UIKit/UIKit.h>
#import <Photos/Photos.h>

static NSString *const exchange = @"/private/var/mobile/Media/iDroidCamera";
static NSString *const pendingKey = @"pendingCapture";

@interface CameraPage : UIViewController
@property(nonatomic,strong) UILabel *status;
@property(nonatomic,strong) UIButton *button;
@property(nonatomic,strong) NSTimer *timer;
@property(nonatomic,strong) UIButton *recent;
@property(nonatomic,strong) NSURL *lastPhoto;
@property(nonatomic) NSUInteger importAttempt;
@end

@implementation CameraPage
- (void)viewDidLoad {
    [super viewDidLoad];
    self.view.backgroundColor = UIColor.systemBackgroundColor;
    UILabel *title = [UILabel new];
    title.text = @"平板相机";
    title.font = [UIFont preferredFontForTextStyle:UIFontTextStyleLargeTitle];
    self.status = [UILabel new];
    self.status.numberOfLines = 0;
    self.status.textAlignment = NSTextAlignmentCenter;
    self.status.text = @"使用这台平板的摄像头拍照，确认后保存到 iOS 照片。";
    self.button = [UIButton buttonWithType:UIButtonTypeSystem];
    self.button.configuration = [UIButtonConfiguration filledButtonConfiguration];
    [self.button setTitle:@"打开相机" forState:UIControlStateNormal];
    [self.button addTarget:self action:@selector(capture) forControlEvents:UIControlEventTouchUpInside];
    self.recent = [UIButton buttonWithType:UIButtonTypeSystem];
    [self.recent setTitle:@"查看或分享最近照片" forState:UIControlStateNormal];
    [self.recent addTarget:self action:@selector(showRecent) forControlEvents:UIControlEventTouchUpInside];
    NSString *lastName = [NSUserDefaults.standardUserDefaults stringForKey:@"lastPhoto"];
    if (lastName) self.lastPhoto = [[self documents] URLByAppendingPathComponent:lastName];
    self.recent.hidden = self.lastPhoto == nil;
    UIStackView *stack = [[UIStackView alloc] initWithArrangedSubviews:@[title,self.status,self.button,self.recent]];
    stack.axis = UILayoutConstraintAxisVertical;
    stack.alignment = UIStackViewAlignmentCenter;
    stack.spacing = 24;
    stack.translatesAutoresizingMaskIntoConstraints = NO;
    [self.view addSubview:stack];
    [NSLayoutConstraint activateConstraints:@[
        [stack.centerYAnchor constraintEqualToAnchor:self.view.centerYAnchor],
        [stack.leadingAnchor constraintEqualToAnchor:self.view.safeAreaLayoutGuide.leadingAnchor constant:24],
        [stack.trailingAnchor constraintEqualToAnchor:self.view.safeAreaLayoutGuide.trailingAnchor constant:-24]
    ]];
    [self resumeCapture];
}

- (NSString *)file:(NSString *)kind {
    NSString *request = [NSUserDefaults.standardUserDefaults stringForKey:pendingKey];
    return request ? [exchange stringByAppendingPathComponent:[kind stringByAppendingString:request]] : nil;
}
- (void)capture {
    if ([NSUserDefaults.standardUserDefaults stringForKey:pendingKey]) {
        [self resumeCapture];
        return;
    }
    NSFileManager *fm = NSFileManager.defaultManager;
    NSError *error = nil;
    if (![fm createDirectoryAtPath:exchange withIntermediateDirectories:YES attributes:nil error:&error]) {
        self.status.text = error.localizedDescription;
        return;
    }
    [NSUserDefaults.standardUserDefaults setObject:NSUUID.UUID.UUIDString forKey:pendingKey];
    if (![[NSData data] writeToFile:[self file:@"take-"] options:NSDataWritingAtomic error:&error]) {
        [NSUserDefaults.standardUserDefaults removeObjectForKey:pendingKey];
        self.status.text = error.localizedDescription;
        return;
    }
    self.status.text = @"请在平板相机取景，拍照后点确认。";
    [self resumeCapture];
}
- (void)resumeCapture {
    if (![NSUserDefaults.standardUserDefaults stringForKey:pendingKey]) return;
    NSFileManager *fm = NSFileManager.defaultManager;
    if (![fm fileExistsAtPath:[self file:@"take-"]] &&
        ![fm fileExistsAtPath:[self file:@"cancel-"]] &&
        ![fm fileExistsAtPath:[[self file:@"photo-"] stringByAppendingPathExtension:@"jpg"]]) {
        [NSUserDefaults.standardUserDefaults removeObjectForKey:pendingKey];
        [self finishWithText:@"上一次拍摄未完成，可以重新拍照。"];
        return;
    }
    [self.timer invalidate];
    self.button.enabled = NO;
    self.timer = [NSTimer scheduledTimerWithTimeInterval:0.75 target:self selector:@selector(checkResult) userInfo:nil repeats:YES];
    [self checkResult];
}
- (void)finishWithText:(NSString *)text {
    [self.timer invalidate];
    self.timer = nil;

    self.button.enabled = YES;
    self.status.text = text;
}
- (void)checkResult {
    NSFileManager *fm = NSFileManager.defaultManager;
    NSString *cancelled = [self file:@"cancel-"];
    if ([fm fileExistsAtPath:cancelled]) {
        [fm removeItemAtPath:cancelled error:nil];
        [NSUserDefaults.standardUserDefaults removeObjectForKey:pendingKey];
        [self finishWithText:@"拍摄已取消。"];
        return;
    }
    NSString *jpg = [[self file:@"photo-"] stringByAppendingPathExtension:@"jpg"];
    if (![fm fileExistsAtPath:jpg]) return;
    NSURL *original = [NSURL fileURLWithPath:jpg];
    NSString *name = original.lastPathComponent;
    NSURL *local = [[self documents] URLByAppendingPathComponent:name];
    NSError *error = nil;
    if (![fm fileExistsAtPath:local.path] && ![fm moveItemAtURL:original toURL:local error:&error]) {
        [self finishWithText:error.localizedDescription];
        return;
    }
    self.lastPhoto = local;
    self.recent.hidden = NO;
    [NSUserDefaults.standardUserDefaults setObject:name forKey:@"lastPhoto"];
    [NSUserDefaults.standardUserDefaults removeObjectForKey:pendingKey];
    [self finishWithText:@"原图已保存在平板相机，正在请求添加到 iOS 图库。"];
    [self saveInLibrary:local];
}
- (NSURL *)documents {
    return [NSFileManager.defaultManager URLsForDirectory:NSDocumentDirectory inDomains:NSUserDomainMask].firstObject;
}
- (void)showRecent {
    if (!self.lastPhoto) return;
    UIActivityViewController *sheet = [[UIActivityViewController alloc] initWithActivityItems:@[self.lastPhoto] applicationActivities:nil];
    sheet.popoverPresentationController.sourceView = self.recent;
    sheet.popoverPresentationController.sourceRect = self.recent.bounds;
    [self presentViewController:sheet animated:YES completion:nil];
}
- (void)saveInLibrary:(NSURL *)photo {
    NSUInteger attempt = ++self.importAttempt;
    __block BOOL finished = NO;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 15*NSEC_PER_SEC), dispatch_get_main_queue(), ^{
        if (!finished && self.importAttempt == attempt)
            self.status.text = @"原图已保存。iOS 图库尚未确认添加，可查看或分享最近照片。";
    });
    [PHPhotoLibrary requestAuthorizationForAccessLevel:PHAccessLevelAddOnly handler:^(PHAuthorizationStatus status) {
        if (status != PHAuthorizationStatusAuthorized && status != PHAuthorizationStatusLimited) {
            dispatch_async(dispatch_get_main_queue(), ^{
                finished = YES;
                if (self.importAttempt == attempt) self.status.text = @"原图已保存。请在设置中允许添加照片。";
            });
            return;
        }
        [[PHPhotoLibrary sharedPhotoLibrary] performChanges:^{
            PHAssetCreationRequest *asset = [PHAssetCreationRequest creationRequestForAsset];
            [asset addResourceWithType:PHAssetResourceTypePhoto fileURL:photo options:nil];
        } completionHandler:^(BOOL success,NSError *error) {
            dispatch_async(dispatch_get_main_queue(), ^{
                finished = YES;
                if (self.importAttempt == attempt)
                    self.status.text = success ? @"已存入 iOS 照片" : @"原图已保存，iOS 图库添加失败。";
            });
        }];
    }];
}
@end

@interface CameraScene : UIResponder <UIWindowSceneDelegate>
@property(nonatomic,strong) UIWindow *window;
@end
@implementation CameraScene
- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session options:(UISceneConnectionOptions *)options {
    self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene *)scene];
    self.window.rootViewController = [CameraPage new];
    [self.window makeKeyAndVisible];
}
@end
@interface CameraDelegate : UIResponder <UIApplicationDelegate>
@end
@implementation CameraDelegate
@end
int main(int argc, char **argv) {
    @autoreleasepool { return UIApplicationMain(argc,argv,nil,NSStringFromClass(CameraDelegate.class)); }
}
