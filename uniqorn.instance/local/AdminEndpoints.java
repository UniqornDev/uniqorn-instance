package local;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import aeonics.data.Data;
import aeonics.entity.Database;
import aeonics.entity.Registry;
import aeonics.entity.Step;
import aeonics.entity.Storage;
import aeonics.entity.Step.Origin;
import aeonics.entity.security.Group;
import aeonics.entity.security.Multifactor;
import aeonics.entity.security.Provider;
import aeonics.entity.security.Role;
import aeonics.entity.security.User;
import aeonics.http.HttpException;
import aeonics.http.Endpoint;
import aeonics.http.Endpoint.Rest;
import aeonics.Boot;
import aeonics.manager.Config;
import aeonics.manager.Executor;
import aeonics.manager.Lifecycle;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Scheduler;
import aeonics.manager.Security;
import aeonics.manager.Snapshot;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.util.Http;
import aeonics.util.StringUtils;

@SuppressWarnings("unused")
public class AdminEndpoints
{
	public static void register()
	{
		/* nothing to do here */
	}
	
	private static void checkCredentials(String password, String mfa)
	{
		Provider.Type provider = Registry.of(Provider.class).get(p -> p.type().equals(StringUtils.toLowerCase(Provider.Local.class)));
		if( provider == null ) throw new HttpException(500, "Security provider unavailable");
		
		// throttled like a login, success is only recorded once both factors passed
		String login = Manager.of(Config.class).get(Security.class, "defaultadmin").asString();
		User.Type admin = Registry.of(User.class).get(x -> login.equals(x.login()));
		if( admin != null && Manager.of(Security.class).isLocked(admin.id()) ) throw new HttpException(429, "Too many attempts");

		User.Type u = provider.authenticate(Data.map().put("username", login).put("password", password));
		if( u == null || !u.hasRole(Role.SUPERADMIN) )
		{
			if( admin != null ) Manager.of(Security.class).recordFailedAuthentication(admin.id());
			throw new HttpException(400, "Invalid credentials");
		}

		boolean pass = false;
		for( Multifactor.Type m : Registry.of(Multifactor.class) )
		{
			if( m.check(u, Data.map().put("otp", mfa)) )
			{
				pass = true;
				break;
			}
		}
		if( !pass )
		{
			Manager.of(Security.class).recordFailedAuthentication(u.id());
			throw new HttpException(400, "Invalid multifactor confirmation");
		}
		Manager.of(Security.class).recordSuccessfulAuthentication(u.id());
	}
	
	private static final Endpoint.Rest.Type account = new Endpoint.Rest() { }
		.template()
		.summary("Create account")
		.description("This endpoint can be used to create a manager account.")
		.add(new Parameter("login")
			.summary("Login")
			.description("The user login name")
			.format(Parameter.Format.TEXT)
			.optional(false)
			.min(3)
			.max(50))
		.add(new Parameter("name")
			.summary("Display name")
			.description("The user display name")
			.format(Parameter.Format.TEXT)
			.optional(false)
			.max(100))
		.add(new Parameter("mfa")
			.summary("Multifactor")
			.description("The multifactor check")
			.format(Parameter.Format.TEXT)
			.optional(false)
			.max(100))
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			String auth = request.content().get("headers").asString("authorization");
			if( !auth.startsWith("Bearer ") ) throw new HttpException(401, "Unauthorized");
			checkCredentials(auth.substring(7), data.asString("mfa"));
			
			if( Registry.of(User.class).filter(u -> u.hasRole(uniqorn.internal.Globals.ROLE_MANAGER) && !u.hasRole(Role.SUPERADMIN)).size() >= Manager.of(Config.class).get(uniqorn.Api.class, "users").asInt() )
				throw new HttpException(429, "Maximum number of users reached");

			if( Registry.of(User.class).get(u -> u.name().equals(data.asString("login")) || u.login().equals(data.asString("login"))) != null )
				throw new HttpException(400, "Duplicate user");

			Provider.Type provider = Registry.of(Provider.class).get(p -> p.type().equals(StringUtils.toLowerCase(Provider.Local.class)));
			
			User.Type manager = Factory.of(User.class).get(User.class).create()
				.name(data.asString("name"))
				.parameter("login", data.asString("login"))
				.addRelation("roles", Registry.of(Role.class).get(uniqorn.internal.Globals.ROLE_MANAGER))
				.addRelation("groups", Group.USERS)
				.cast()
				;
			
			String password = Manager.of(Security.class).randomHash();
			provider.join(Data.map().put("password", password).put("username", manager.login()), manager);
			
			// do a snapshot now
			Manager.of(Snapshot.class).create("auto");

			return Data.map().put("success", true).put("password", password);
		})
		.url("/account")
		.method("POST")
		;
		
	private static final Endpoint.Rest.Type dns = new Endpoint.Rest() { }
		.template()
		.summary("Update DNS")
		.description("Update the OIDC issuer to match the new instance DNS and take a snapshot.")
		.add(new Parameter("dns")
			.summary("DNS")
			.description("The new instance DNS")
			.format(Parameter.Format.TEXT)
			.optional(false)
			.min(3)
			.max(200))
		.add(new Parameter("mfa")
			.summary("Multifactor")
			.description("The multifactor check")
			.format(Parameter.Format.TEXT)
			.optional(false)
			.max(100))
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			String auth = request.content().get("headers").asString("authorization");
			if( !auth.startsWith("Bearer ") ) throw new HttpException(401, "Unauthorized");
			checkCredentials(auth.substring(7), data.asString("mfa"));

			Manager.of(Config.class).set(Security.class, "oidcissuer", "https://" + data.asString("dns"));
			Manager.of(Snapshot.class).create("auto");

			return Data.map().put("success", true);
		})
		.url("/dns")
		.method("POST")
		;

	private static final Endpoint.Rest.Type destroy = new Endpoint.Rest() { }
		.template()
		.summary("Clear instance")
		.description("Removes all the user data of this instance, its storage and its snapshots, then restarts it empty. "
			+ "This is a quick sweep: a full clear is a redeployment.")
		.add(new Parameter("mfa")
			.summary("Multifactor")
			.description("The multifactor check")
			.format(Parameter.Format.TEXT)
			.optional(false)
			.max(100))
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			String auth = request.content().get("headers").asString("authorization");
			if( !auth.startsWith("Bearer ") ) throw new HttpException(401, "Unauthorized");
			checkCredentials(auth.substring(7), data.asString("mfa"));
			
			// fails at once when the root storage is not available, before anything is scheduled
			Storage.Type root = Constants.rootStorage();
			Snapshot snapshots = Manager.of(Snapshot.class);
			
			// the last step of the shutdown: the snapshots are removed by name, wherever the snapshot store is, then
			// the root storage, even when the snapshots could not be listed
			Lifecycle.after(Lifecycle.Phase.SHUTDOWN, () ->
			{
				try
				{
					for( String name : snapshots.list() )
					{
						try { snapshots.remove(name); }
						catch(Exception e) { Manager.of(Logger.class).warning(uniqorn.Api.class, "Snapshot {} not removed by the clear: {}", name, e.getMessage()); }
					}
				}
				catch(Exception e) { Manager.of(Logger.class).warning(uniqorn.Api.class, "Snapshots not listed by the clear: {}", e.getMessage()); }
				root.remove("");
			});
			
			// the reboot drops the user data held in memory
			Manager.of(Scheduler.class).in((time) -> { Boot.MAIN.interrupt(); }, 100);
			
			return Data.map().put("success", true);
		})
		.url("/clear")
		.method("DELETE")
		;
}
