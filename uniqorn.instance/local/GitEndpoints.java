package local;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.entity.Storage;
import aeonics.entity.security.Token;
import aeonics.entity.security.User;
import aeonics.http.Endpoint;
import aeonics.http.HttpException;
import aeonics.http.Endpoint.Rest;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.template.Parameter;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Tuple;
import uniqorn.git.Git;
import uniqorn.git.Bare;
import uniqorn.git.Operations;
import uniqorn.git.Sync;
import uniqorn.git.ProtocolV1;
import uniqorn.git.ProtocolV2;

@SuppressWarnings("unused")
public class GitEndpoints
{
	public static final String ROOT = "/git";
	
	public static void register() 
	{
		/* nothing to do */
	}
	
	private static Endpoint.Type refs = new Endpoint.Rest() { }
		.template()
		.summary("Returns GIT refs")
		.description("This endpoint is part of the smart http git protocol and returns the refs requested by the client")
		.add(new Parameter("service")
			.summary("Service")
			.description("The requested service: 'git-upload-pack' or 'git-receive-pack'")
			.format(Parameter.Format.TEXT)
			.optional(false))
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			if( request.content().get("headers").isEmpty("authorization") )
			{
				return Data.map()
						.put("isHttpResponse", true)
						.put("code", 401)
						.put("headers", Data.map().put("WWW-Authenticate", "Basic realm=\"restricted\""))
						;
			}
			else
			{
				String b64 = request.content().get("headers").asString("authorization");
				if( !b64.startsWith("Basic ") ) throw new HttpException(403, "Invalid authentication type");
				String[] raw = StringUtils.split(new String(Base64.getDecoder().decode(b64.substring(6)), StandardCharsets.UTF_8), ":");
				if( raw.length != 2 ) throw new HttpException(403, "Invalid authentication encoding");
				Token t = Manager.of(Security.class).authenticate(raw[1], true);
				if( t == null ) throw new HttpException(403, "Invalid token");
				if( !t.inScope("git") ) throw new HttpException(403, "Invalid scope");
				if( !t.user().login().equals(raw[0]) ) throw new HttpException(403, "Token mismatch");
				user = t.user();
			}
				
			Storage.Type store = Git.store();
			
			synchronized(store)
			{
				if( !user.hasRole(Constants.ROLE_CONTRIBUTOR) && !user.hasRole(Constants.ROLE_MANAGER) )
					throw new HttpException(403, "Invalid role");
				
				if( !data.asString("service").equals("git-upload-pack") && !data.asString("service").equals("git-receive-pack") )
					throw new HttpException(400, "Invalid service request");

				String gitProtocol = request.content().get("headers").asString("git-protocol");
				boolean isV2 = gitProtocol != null && gitProtocol.contains("version=2");

				byte[] pack;
				if( isV2 && data.asString("service").equals("git-upload-pack") )
				{
					pack = ProtocolV2.encodeCapabilityAdvertisement();
				}
				else
				{
					Map<String, String> refs = Operations.refs(
						store,
						Git.root()
						);
					pack = ProtocolV1.encodeRefsResponse(data.asString("service"), refs);
				}

				return Data.map()
					.put("isHttpResponse", true)
					.put("code", 200)
					.put("body", new String(pack, StandardCharsets.ISO_8859_1))
					.put("headers", Data.map().put("content-encoding", null))
					.put("mime", data.asString("service").equals("git-upload-pack") ? "application/x-git-upload-pack-advertisement" : "application/x-git-receive-pack-advertisement");
			}
		})
		.url(ROOT + "/info/refs")
		.method("GET")
		;
	
	private static Endpoint.Type upload = new Endpoint.Rest() { }
		.template()
		.summary("Returns GIT objects")
		.description("This endpoint is part of the smart http git protocol and returns the response to a fetch/pull command")
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			if( request.content().get("headers").isEmpty("authorization") )
			{
				return Data.map()
						.put("isHttpResponse", true)
						.put("code", 401)
						.put("headers", Data.map().put("WWW-Authenticate", "Basic realm=\"restricted\""))
						;
			}
			else
			{
				String b64 = request.content().get("headers").asString("authorization");
				if( !b64.startsWith("Basic ") ) throw new HttpException(403, "Invalid authentication type");
				String[] raw = StringUtils.split(new String(Base64.getDecoder().decode(b64.substring(6)), StandardCharsets.UTF_8), ":");
				if( raw.length != 2 ) throw new HttpException(403, "Invalid authentication encoding");
				Token t = Manager.of(Security.class).authenticate(raw[1], true);
				if( t == null ) throw new HttpException(403, "Invalid token");
				if( !t.inScope("git") ) throw new HttpException(403, "Invalid scope");
				if( !t.user().login().equals(raw[0]) ) throw new HttpException(403, "Token mismatch");
				user = t.user();
			}
			
			byte[] pack = null;
			Storage.Type store = Git.store();
			
			synchronized(store)
			{
				try
				{
					if( !user.hasRole(Constants.ROLE_CONTRIBUTOR) && !user.hasRole(Constants.ROLE_MANAGER) )
						throw new HttpException(403, "Invalid role");

					if( !request.content().get("headers").asString("content-type").equals("application/x-git-upload-pack-request") )
						throw new HttpException(400, "Invalid mime type");

					String upload = request.content().get("body").asString();

					String gitProtocol = request.content().get("headers").asString("git-protocol");
					boolean isV2 = gitProtocol != null && gitProtocol.contains("version=2");

					if( isV2 )
					{
						String command = ProtocolV2.parseCommand(upload);
						if( "ls-refs".equals(command) )
						{
							Tuple<Boolean, Tuple<Boolean, List<String>>> args = ProtocolV2.decodeLsRefsRequest(upload);
							boolean symrefs = args.a;
							boolean peelArg = args.b.a;
							List<String> prefixes = args.b.b;

							Map<String, String> refs = Operations.refs(store, Git.root());
							String head = store.getString(Git.root() + "/HEAD");
							if( head == null || !head.startsWith("ref: refs/heads/") )
								throw new HttpException(400, "Repository HEAD is not a valid symbolic ref");
							String headBranch = head.substring("ref: refs/heads/".length()).trim();

							pack = ProtocolV2.encodeLsRefsResponse(refs, symrefs, peelArg, prefixes, headBranch);
						}
						else if( "fetch".equals(command) )
						{
							Tuple<Tuple<Set<String>, Set<String>>, Tuple<Boolean, Set<String>>> fetchArgs = ProtocolV2.decodeFetchRequest(upload);

							Set<String> wants = fetchArgs.a.a;
							Set<String> haves = fetchArgs.a.b;
							boolean done = fetchArgs.b.a;
							boolean noProgress = fetchArgs.b.b.contains("no-progress");

							Tuple<String, List<Tuple<String, byte[]>>> objects = Operations.pull(
								store,
								Git.root(),
								wants,
								haves);

							pack = ProtocolV2.encodeFetchResponse(objects, done, noProgress);
						}
						else
						{
							throw new HttpException(400, "Unknown or unsupported v2 command: " + command);
						}
					}
					else
					{
						Tuple<Set<String>, Set<String>> list = ProtocolV1.decodeUploadRequest(upload);

						Tuple<String, List<Tuple<String, byte[]>>> objects = Operations.pull(
							store,
							Git.root(),
							list.a,
							list.b);

						pack = ProtocolV1.encodeUploadResponse(objects);
					}
				}
				catch(Exception e)
				{
					Manager.of(Logger.class).info(Git.class, e);
					try( ByteArrayOutputStream out = new ByteArrayOutputStream() )
					{
						ProtocolV1.writePktLine(out, "ERR " + (e instanceof HttpException ? ((HttpException)e).data : e.getMessage()));
						ProtocolV1.writeFlush(out);
						pack = out.toByteArray();
					}
					catch (IOException x){ /* this never happens */ }
				}
				
				return Data.map()
					.put("isHttpResponse", true)
					.put("code", 200)
					.put("body", new String(pack, StandardCharsets.ISO_8859_1))
					.put("headers", Data.map().put("content-encoding", null))
					.put("mime", "application/x-git-upload-pack-result");
			}
		})
		.url(ROOT + "/git-upload-pack")
		.method("POST")
		;

	
	private static Endpoint.Type receive = new Endpoint.Rest() { }
		.template()
		.summary("Accepts GIT objects")
		.description("This endpoint is part of the smart http git protocol and accepts objects for a push command")
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			if( request.content().get("headers").isEmpty("authorization") )
			{
				return Data.map()
						.put("isHttpResponse", true)
						.put("code", 401)
						.put("headers", Data.map().put("WWW-Authenticate", "Basic realm=\"restricted\""))
						;
			}
			else
			{
				String b64 = request.content().get("headers").asString("authorization");
				if( !b64.startsWith("Basic ") ) throw new HttpException(403, "Invalid authentication type");
				String[] raw = StringUtils.split(new String(Base64.getDecoder().decode(b64.substring(6)), StandardCharsets.UTF_8), ":");
				if( raw.length != 2 ) throw new HttpException(403, "Invalid authentication encoding");
				Token t = Manager.of(Security.class).authenticate(raw[1], true);
				if( t == null ) throw new HttpException(403, "Invalid token");
				if( !t.inScope("git") ) throw new HttpException(403, "Invalid scope");
				if( !t.user().login().equals(raw[0]) ) throw new HttpException(403, "Token mismatch");
				user = t.user();
			}
			
			byte[] response = null;
			Storage.Type store = Git.store();
			
			synchronized(store)
			{
				try
				{
					if( !user.hasRole(Constants.ROLE_CONTRIBUTOR) && !user.hasRole(Constants.ROLE_MANAGER) )
						throw new HttpException(403, "Invalid role");
					
					if( !request.content().get("headers").asString("content-type").equals("application/x-git-receive-pack-request") )
						throw new HttpException(400, "Invalid mime type");
					
					byte[] receive = request.content().get("body").asString().getBytes(StandardCharsets.ISO_8859_1);
					
					Tuple<Map<String, Tuple<String, String>>, List<Tuple<String, byte[]>>> list = ProtocolV1.decodeReceiveRequest(receive);
					Map<String, Tuple<String, String>> refs = list.a;
					List<Tuple<String, byte[]>> objects = list.b;
					
					Operations.push(
						store, 
						Git.root(),
						refs,
						objects);
					
					String status = null;
					Tuple<String, String> main = refs.get("refs/heads/main");
					if( main == null )
					{
						status = "No changes detected on 'main' branch.\nNothing to deploy.";
					}
					else
					{
						status = Sync.apply(Bare.affectedFiles(
							store, 
							Git.root(),
							main.a,
							main.b));
					}
					
					response = ProtocolV1.encodeReceiveResponse(refs, status);
				}
				catch(Exception e)
				{
					Manager.of(Logger.class).info(Git.class, e);
					response = ProtocolV1.encodeReceiveError((e instanceof HttpException ? ((HttpException)e).data.toString() : e.getMessage()));
				}
				
				return Data.map()
					.put("isHttpResponse", true)
					.put("code", 200)
					.put("body", new String(response, StandardCharsets.ISO_8859_1))
					.put("headers", Data.map().put("content-encoding", null))
					.put("mime", "application/x-git-receive-pack-result");
			}
		})
		.url(ROOT + "/git-receive-pack")
		.method("POST")
		;
}
