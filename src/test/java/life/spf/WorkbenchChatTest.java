package life.spf;

import java.nio.file.*;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkbenchChatTest {
    @Test void conversationsStaySeparateAcrossSwitchesAndRestart(@TempDir Path root) throws Exception {
        Path project=Files.createDirectory(root.resolve("project"));
        Path other=Files.createDirectory(root.resolve("other"));
        String session;
        try(var runtime=new LifeTwinRuntime(root.resolve("db"))){
            var contexts=new ArrayList<String>();
            Workbench.ChatModel model=(id,context,q)->{contexts.add(context);return "收到";};
            var service=new AssistantService(runtime,project,model);
            service.reply("deepseek-v4-flash","默认对话独有内容");
            session=service.newChat().session();
            assertTrue(service.state(session).messages().isEmpty());
            service.reply("deepseek-v4-flash","第二个对话",session);
            assertFalse(contexts.getLast().contains("默认对话独有内容"));
            assertEquals("默认对话独有内容",service.state().messages().getFirst().content());
            assertThrows(IllegalArgumentException.class,()->new AssistantService(runtime,other,model).state(session));
        }
        try(var runtime=new LifeTwinRuntime(root.resolve("db"))){
            var state=new AssistantService(runtime,project,(m,c,q)->"").state(session);
            assertEquals(2,state.chats().size());
            assertEquals("第二个对话",state.chats().getFirst().title());
            assertEquals(2,state.messages().size());
        }
    }
}
