#import <JavaScriptCore/JavaScriptCore.h>
#import <AVFoundation/AVFoundation.h>
#import <CommonCrypto/CommonDigest.h>

// The probe exposes only the bundled scoreboard fixture, with a one-turn grant.
struct Probe {
    bool local=false;
    JSContext *js=nil;
    AVAudioEngine *engine=nil;
    AVAudioPlayerNode *player=nil;
    AVAudioFormat *format=nil;
    NSUInteger frames=0, flushes=0;

    bool install() {
        const char *path=getenv("PHUB_SCORE_FIXTURE");
        if (!path) return false;
        NSData *data=[NSData dataWithContentsOfFile:@(path)];
        if (!data || data.length!=1125) return false;
        unsigned char digest[CC_SHA256_DIGEST_LENGTH];
        CC_SHA256(data.bytes,(CC_LONG)data.length,digest);
        NSMutableString *hex=[NSMutableString string];
        for (auto b : digest) [hex appendFormat:@"%02x",b];
        if (![hex isEqual:@"b30b8896022197971fc49b50addc18cd0658d168135c26f88f698db62777b5b9"]) return false;
        NSString *script=[[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
        js=[JSContext new];
        [js evaluateScript:[script stringByReplacingOccurrencesOfString:@"export { createService };" withString:@""]];
        [js evaluateScript:@R"JS(
          const service=createService({emit(){}});
          service.methods.setScore({score:7,expectedRevision:0});
          let authorized=true; var reads=0, revoked=false;
          function dispatch(req) {
            const {id,params}=req;
            if(!authorized || req.jsonrpc!=='2.0' || req.method!=='tools/call'
               || params.name!=='score_get' || Object.keys(params.arguments).length
               || params._meta['io.modelcontextprotocol/protocolVersion']!=='2026-07-28')
              return {jsonrpc:'2.0',id,error:{code:-32602,message:'Denied'}};
            reads++;const {score,revision}=service.methods.getState();
            return {jsonrpc:'2.0',id,result:{resultType:'complete',isError:false,structuredContent:{score,revision}}};
          }
          function revoke(){authorized=false;revoked=true}
        )JS"];
        return !js.exception;
    }
    NSDictionary *call(NSDictionary *event) {
        if (!js) return nil;
        NSString *identifier=NSUUID.UUID.UUIDString;
        NSDictionary *request=@{@"id":identifier,@"jsonrpc":@"2.0",@"method":@"tools/call",
          @"params":@{@"name":event[@"name"],@"arguments":event[@"args"],
            @"_meta":@{@"io.modelcontextprotocol/protocolVersion":@"2026-07-28"}}};
        NSDictionary *response=[[js[@"dispatch"] callWithArguments:@[request]] toDictionary];
        if (![response[@"id"] isEqual:identifier] || ![response[@"jsonrpc"] isEqual:@"2.0"]) return nil;
        return response[@"result"][@"structuredContent"];
    }
    bool openAudio() {
        engine=[AVAudioEngine new];
        player=[AVAudioPlayerNode new];
        format=[[AVAudioFormat alloc] initStandardFormatWithSampleRate:24000 channels:1];
        [engine attachNode:player];
        [engine connect:player to:engine.mainMixerNode format:format];
        return [engine startAndReturnError:nil];
    }
    bool enqueue(NSString *delta) {
        NSData *data=[[NSData alloc] initWithBase64EncodedString:delta options:0];
        if (!data.length || data.length%2) return false;
        AVAudioFrameCount n=(AVAudioFrameCount)data.length/2;
        AVAudioPCMBuffer *buf=[[AVAudioPCMBuffer alloc] initWithPCMFormat:format frameCapacity:n];
        buf.frameLength=n;
        auto pcm=(const int16_t *)data.bytes;
        for (unsigned i=0;i<n;i++) buf.floatChannelData[0][i]=pcm[i]/32768.f;
        [player scheduleBuffer:buf completionHandler:nil];
        if (!player.playing) [player play];
        return true;
    }
    void flush() {
        AVAudioTime *time=player.lastRenderTime;
        if (time && player.playing) {
            auto samples=[player playerTimeForNodeTime:time].sampleTime;
            if (samples>0) frames+=samples;
        }
        [player stop];
        flushes++;
    }
    ~Probe(){[engine stop];}
};
